<?php
/**
 * The team photo library: photos and videos kept in a DigitalOcean Space,
 * browsed like a phone's gallery in the web app and the Android app.
 *
 * The Space is the store; these tables are an index of it, so the apps can
 * ask for "all photos, newest first" or "this folder" in one quick query
 * instead of walking the bucket (S3 can only list in name order, a
 * thousand at a time). The index is filled by a sync that walks the Space
 * — on first use, from the Photo library page, and quietly in the
 * background every few minutes — and kept current by the apps themselves
 * as they upload and delete.
 *
 *   gallery_items    one row per file (and per thumbnail, kind 'thumb')
 *   gallery_folders  folders created here or found in the Space, and the
 *                    password of a locked one
 *   gallery_unlocks  which signed-in device has opened which locked
 *                    folder, until when
 *
 * Every file is shown through a pre-signed link that expires, so files can
 * stay private in the Space and a locked folder's photos cannot be opened
 * by anyone who merely guesses their address. Uploads are made private.
 *
 * Paths: an object's key is ROOT + folder + name, where ROOT is the
 * library's folder inside the Space (blank = the whole Space). `folder` is
 * stored relative to ROOT, '' for the top, else "Events/Diwali/".
 * Thumbnails live at ROOT + ".thumbs/" + folder + name + ".jpg", made by
 * the app that uploaded the file.
 */
declare(strict_types=1);

require_once __DIR__ . '/lib_spaces.php';

const GALLERY_PAGE        = 60;
const GALLERY_UNLOCK_MIN  = 30;           // an opened locked folder stays open this long
const GALLERY_LINK_WINDOW = 10800;        // links are re-signed every 3 h…
const GALLERY_LINK_LIFE   = 21600;        // …and each lives 6 h, so one is always good for 3 h
const GALLERY_SYNC_EVERY  = 600;          // background re-sync at most every 10 min
const GALLERY_MAX_UPLOAD  = 2147483648;   // 2 GB a file
const GALLERY_THUMB_DIR   = '.thumbs/';

const GALLERY_IMAGE_EXT = ['jpg', 'jpeg', 'png', 'gif', 'webp', 'heic', 'heif', 'avif', 'bmp'];
const GALLERY_VIDEO_EXT = ['mp4', 'mov', 'm4v', 'webm', '3gp', 'mkv', 'avi'];

function gallery_ensure_schema(mysqli $conn): void {
    static $done = false;
    if ($done) return;
    $conn->query("CREATE TABLE IF NOT EXISTS `gallery_items` (
      `id` int(10) unsigned NOT NULL AUTO_INCREMENT,
      `okey` varchar(512) NOT NULL,
      `folder` varchar(512) NOT NULL DEFAULT '',
      `name` varchar(255) NOT NULL,
      `kind` varchar(8) NOT NULL,
      `mime` varchar(100) DEFAULT NULL,
      `size` bigint(20) unsigned NOT NULL DEFAULT 0,
      `taken_at` datetime NOT NULL,
      `has_thumb` tinyint(1) NOT NULL DEFAULT 0,
      `thumb_tries` tinyint(3) unsigned NOT NULL DEFAULT 0,
      `is_private` tinyint(1) NOT NULL DEFAULT 0,
      `width` int(11) DEFAULT NULL,
      `height` int(11) DEFAULT NULL,
      `uploaded_by` int(11) DEFAULT NULL,
      `seen_run` int(10) unsigned NOT NULL DEFAULT 0,
      `created_at` datetime NOT NULL DEFAULT current_timestamp(),
      PRIMARY KEY (`id`),
      UNIQUE KEY `uq_gallery_okey` (`okey`),
      KEY `idx_gallery_kind_taken` (`kind`,`taken_at`),
      KEY `idx_gallery_folder` (`folder`(191))
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci");
    // Added after the first release: a table made then lacks it.
    if ($conn->query("SHOW COLUMNS FROM gallery_items LIKE 'thumb_tries'")->num_rows === 0) {
        $conn->query("ALTER TABLE gallery_items ADD COLUMN thumb_tries tinyint(3) unsigned NOT NULL DEFAULT 0 AFTER has_thumb");
    }
    $conn->query("CREATE TABLE IF NOT EXISTS `gallery_folders` (
      `id` int(10) unsigned NOT NULL AUTO_INCREMENT,
      `path` varchar(512) NOT NULL,
      `password_hash` varchar(255) DEFAULT NULL,
      `locked_by` int(11) DEFAULT NULL,
      `created_by` int(11) DEFAULT NULL,
      `created_at` datetime NOT NULL DEFAULT current_timestamp(),
      PRIMARY KEY (`id`),
      UNIQUE KEY `uq_gallery_folder_path` (`path`)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci");
    $conn->query("CREATE TABLE IF NOT EXISTS `gallery_unlocks` (
      `id` int(10) unsigned NOT NULL AUTO_INCREMENT,
      `token_id` int(11) NOT NULL,
      `path` varchar(512) NOT NULL,
      `expires_at` datetime NOT NULL,
      PRIMARY KEY (`id`),
      KEY `idx_gallery_unlock_token` (`token_id`)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci");
    $done = true;
}

// ── Small helpers ──────────────────────────────────────────────────────

function gallery_setting(mysqli $conn, string $key): string {
    $s = $conn->prepare('SELECT sval FROM app_settings WHERE skey = ?');
    $s->bind_param('s', $key);
    $s->execute();
    $row = $s->get_result()->fetch_assoc();
    $s->close();
    return $row ? (string)$row['sval'] : '';
}

/** Replace the row outright (see push_state_set for why). */
function gallery_setting_set(mysqli $conn, string $key, string $value): void {
    $s = $conn->prepare('DELETE FROM app_settings WHERE skey = ?');
    $s->bind_param('s', $key);
    $s->execute();
    $s->close();
    $s = $conn->prepare('INSERT INTO app_settings (skey, sval) VALUES (?, ?)');
    $s->bind_param('ss', $key, $value);
    $s->execute();
    $s->close();
}

function gallery_like(string $prefix): string {
    return addcslashes($prefix, '\\%_') . '%';
}

function gallery_kind(string $name, string $mime = ''): string {
    $ext = strtolower(pathinfo($name, PATHINFO_EXTENSION));
    if (in_array($ext, GALLERY_IMAGE_EXT, true) || str_starts_with($mime, 'image/')) return 'image';
    if (in_array($ext, GALLERY_VIDEO_EXT, true) || str_starts_with($mime, 'video/')) return 'video';
    return 'other';
}

/** "Events/Diwali/IMG_1.jpg" → "Events/Diwali/"; "a.jpg" → "". */
function gallery_folder_of(string $rel): string {
    $p = strrpos($rel, '/');
    return $p === false ? '' : substr($rel, 0, $p + 1);
}

/** A folder path as typed or sent: trimmed, single slashes, trailing slash, no "..". */
function gallery_clean_folder(string $path): string {
    $path = trim(str_replace('\\', '/', $path));
    $parts = array_values(array_filter(explode('/', $path), fn ($p) => $p !== '' && $p !== '.' && $p !== '..'));
    return $parts ? implode('/', $parts) . '/' : '';
}

/** A file or folder name safe in a URL and on every phone: letters, digits, space, - _ . ( ) */
function gallery_clean_name(string $name, int $max = 120): string {
    $name = preg_replace('/[^\p{L}\p{N} ._()\-]+/u', '-', $name) ?? 'file';
    $name = trim(preg_replace('/\s+/', ' ', $name), " .-");
    return mb_substr($name === '' ? 'file' : $name, 0, $max);
}

function gallery_thumb_key(array $cfg, string $okey): string {
    return $cfg['root'] . GALLERY_THUMB_DIR . substr($okey, strlen($cfg['root'])) . '.jpg';
}

/** The start of the current link window: every link signed in it is the same. */
function gallery_sign_time(): int {
    return intdiv(time(), GALLERY_LINK_WINDOW) * GALLERY_LINK_WINDOW;
}

function gallery_link(array $cfg, string $key, ?string $downloadName = null): string {
    $q = [];
    if ($downloadName !== null) {
        $q['response-content-disposition'] = 'attachment; filename="' . str_replace('"', '', $downloadName) . '"';
    }
    return spaces_presign($cfg, 'GET', $key, GALLERY_LINK_LIFE, $q, gallery_sign_time());
}

// ── Locks ──────────────────────────────────────────────────────────────

/** Locked folder paths. */
function gallery_locked(mysqli $conn): array {
    $out = [];
    $r = $conn->query('SELECT path FROM gallery_folders WHERE password_hash IS NOT NULL');
    while ($r && ($row = $r->fetch_assoc())) $out[] = (string)$row['path'];
    return $out;
}

/** Locked folders this device has opened and not yet timed out of. */
function gallery_opened(mysqli $conn, int $tokenId): array {
    $conn->query('DELETE FROM gallery_unlocks WHERE expires_at < NOW()');
    $s = $conn->prepare('SELECT path FROM gallery_unlocks WHERE token_id = ?');
    $s->bind_param('i', $tokenId);
    $s->execute();
    $r = $s->get_result();
    $out = [];
    while ($row = $r->fetch_assoc()) $out[] = (string)$row['path'];
    $s->close();
    return $out;
}

/** Folders this device cannot see into: locked and not opened. */
function gallery_hidden(mysqli $conn, int $tokenId): array {
    return array_values(array_diff(gallery_locked($conn), gallery_opened($conn, $tokenId)));
}

function gallery_is_hidden(string $folder, array $hidden): bool {
    foreach ($hidden as $h) if (str_starts_with($folder, $h)) return true;
    return false;
}

/** The locked folder that stops this one being seen, if any. */
function gallery_blocking_lock(string $folder, array $hidden): ?string {
    foreach ($hidden as $h) if (str_starts_with($folder, $h)) return $h;
    return null;
}

/** " AND folder NOT LIKE …" for every hidden folder. */
function gallery_hidden_sql(mysqli $conn, array $hidden, string $col = 'folder'): string {
    $sql = '';
    foreach ($hidden as $h) $sql .= " AND $col NOT LIKE '" . $conn->real_escape_string(gallery_like($h)) . "'";
    return $sql;
}

function gallery_folder_row(mysqli $conn, string $path): ?array {
    $s = $conn->prepare('SELECT * FROM gallery_folders WHERE path = ?');
    $s->bind_param('s', $path);
    $s->execute();
    $row = $s->get_result()->fetch_assoc();
    $s->close();
    return $row ?: null;
}

/** Does this folder exist — made here, found as a marker, or holding files? */
function gallery_folder_exists(mysqli $conn, string $path): bool {
    if ($path === '') return true;
    if (gallery_folder_row($conn, $path)) return true;
    $like = gallery_like($path);
    $s = $conn->prepare("SELECT 1 FROM gallery_items WHERE folder LIKE ? AND kind <> 'thumb' LIMIT 1");
    $s->bind_param('s', $like);
    $s->execute();
    $has = (bool)$s->get_result()->fetch_row();
    $s->close();
    return $has;
}

// ── Reading ────────────────────────────────────────────────────────────

/** One file as the apps receive it. */
function gallery_item_out(array $cfg, array $r, array $names = []): array {
    $key = (string)$r['okey'];
    $full = gallery_link($cfg, $key);
    $thumb = (int)$r['has_thumb'] === 1 ? gallery_link($cfg, gallery_thumb_key($cfg, $key)) : null;
    return [
        'id'       => (int)$r['id'],
        'name'     => (string)$r['name'],
        'folder'   => (string)$r['folder'],
        'kind'     => (string)$r['kind'],
        'mime'     => (string)($r['mime'] ?? ''),
        'size'     => (int)$r['size'],
        'taken_at' => (string)$r['taken_at'],
        'width'    => $r['width'] !== null ? (int)$r['width'] : null,
        'height'   => $r['height'] !== null ? (int)$r['height'] : null,
        // A photo without a thumbnail shows itself, scaled; a video without
        // one shows a play mark on a plain tile.
        'thumb'    => $thumb ?? ($r['kind'] === 'image' ? $full : null),
        'url'      => $full,
        'by'       => isset($r['uploaded_by']) && $r['uploaded_by'] !== null ? ($names[(int)$r['uploaded_by']] ?? null) : null,
    ];
}

function gallery_admin_names(mysqli $conn): array {
    $out = [];
    $r = $conn->query('SELECT id, name FROM admins');
    while ($r && ($row = $r->fetch_assoc())) $out[(int)$row['id']] = (string)$row['name'];
    return $out;
}

/** "1712345678:42" → [unix, id]. */
function gallery_cursor(string $after): ?array {
    if (!preg_match('/^(\d+):(\d+)$/', $after, $m)) return null;
    return [(int)$m[1], (int)$m[2]];
}

/**
 * A page of files, newest first: in one folder ($folder) or everywhere
 * ($folder null), photos, videos or both.
 */
function gallery_page(mysqli $conn, array $cfg, array $hidden, ?string $folder, string $kind, string $after): array {
    $where = "kind IN ('image','video')";
    $types = '';
    $args = [];
    if ($kind === 'image' || $kind === 'video') { $where = 'kind = ?'; $types .= 's'; $args[] = $kind; }
    if ($folder !== null) { $where .= ' AND folder = ?'; $types .= 's'; $args[] = $folder; }
    $where .= gallery_hidden_sql($conn, $hidden);
    if (($c = gallery_cursor($after)) !== null) {
        $t = date('Y-m-d H:i:s', $c[0]);
        $where .= ' AND (taken_at < ? OR (taken_at = ? AND id < ?))';
        $types .= 'ssi';
        array_push($args, $t, $t, $c[1]);
    }
    $limit = GALLERY_PAGE + 1;
    $s = $conn->prepare("SELECT * FROM gallery_items WHERE $where ORDER BY taken_at DESC, id DESC LIMIT $limit");
    if ($types !== '') $s->bind_param($types, ...$args);
    $s->execute();
    $rows = $s->get_result()->fetch_all(MYSQLI_ASSOC);
    $s->close();
    $next = null;
    if (count($rows) > GALLERY_PAGE) {
        array_pop($rows);
        $last = end($rows);
        $next = strtotime((string)$last['taken_at']) . ':' . $last['id'];
    }
    $names = gallery_admin_names($conn);
    return ['items' => array_map(fn ($r) => gallery_item_out($cfg, $r, $names), $rows), 'next' => $next];
}

/** The folders directly inside $path, each with counts and a cover. */
function gallery_subfolders(mysqli $conn, array $cfg, string $path, array $hidden, array $locked): array {
    $like = gallery_like($path);
    $children = [];
    $add = function (string $f) use ($path, &$children) {
        if ($f === $path || !str_starts_with($f, $path)) return null;
        $rest = substr($f, strlen($path));
        $child = $path . substr($rest, 0, strpos($rest, '/') + 1);
        if (!isset($children[$child])) $children[$child] = ['photos' => 0, 'videos' => 0, 'latest' => null, 'album' => false];
        return $child;
    };

    $s = $conn->prepare("SELECT folder, SUM(kind = 'image') photos, SUM(kind = 'video') videos, MAX(taken_at) latest
                           FROM gallery_items WHERE kind IN ('image','video','other') AND folder LIKE ? GROUP BY folder");
    $s->bind_param('s', $like);
    $s->execute();
    $r = $s->get_result();
    while ($row = $r->fetch_assoc()) {
        $child = $add((string)$row['folder']);
        if ($child === null || gallery_is_hidden((string)$row['folder'], $hidden)) continue;
        $children[$child]['photos'] += (int)$row['photos'];
        $children[$child]['videos'] += (int)$row['videos'];
        if ($row['latest'] && ($children[$child]['latest'] === null || $row['latest'] > $children[$child]['latest'])) {
            $children[$child]['latest'] = $row['latest'];
        }
    }
    $s->close();
    $s = $conn->prepare('SELECT path FROM gallery_folders WHERE path LIKE ?');
    $s->bind_param('s', $like);
    $s->execute();
    $r = $s->get_result();
    // A folder made as an album (here, or as an empty folder in the Space)
    // shows even while it is empty.
    while ($row = $r->fetch_assoc()) {
        $child = $add((string)$row['path']);
        if ($child !== null) $children[$child]['album'] = true;
    }
    $s->close();

    $names = gallery_admin_names($conn);
    $out = [];
    foreach ($children as $child => $c) {
        $isLocked = in_array($child, $locked, true);
        $blocked = gallery_is_hidden($child, $hidden);
        // Only documents or other files inside: not something a gallery shows.
        if (!$blocked && !$c['album'] && ($c['photos'] + $c['videos']) === 0) continue;
        $cover = null;
        if (!$blocked && ($c['photos'] + $c['videos']) > 0) {
            // Newest photo or video anywhere inside, not in a hidden folder.
            $cl = gallery_like($child);
            $s = $conn->prepare("SELECT * FROM gallery_items WHERE kind IN ('image','video') AND folder LIKE ?"
                . gallery_hidden_sql($conn, $hidden) . ' ORDER BY has_thumb DESC, taken_at DESC LIMIT 1');
            $s->bind_param('s', $cl);
            $s->execute();
            $row = $s->get_result()->fetch_assoc();
            $s->close();
            if ($row) $cover = gallery_item_out($cfg, $row, $names);
        }
        $out[] = [
            'path'   => $child,
            'name'   => rtrim(substr($child, strlen($path)), '/'),
            'photos' => $blocked ? null : $c['photos'],
            'videos' => $blocked ? null : $c['videos'],
            'latest' => $blocked ? null : $c['latest'],
            'locked' => $isLocked,
            'open'   => $isLocked && !$blocked,
            'cover'  => $cover ? ($cover['thumb'] ?? null) : null,
            'cover_kind' => $cover['kind'] ?? null,
        ];
    }
    // Newest first, as a phone lists its albums; empty folders after, by name.
    usort($out, function ($a, $b) {
        if (($a['latest'] ?? '') !== ($b['latest'] ?? '')) return strcmp((string)$b['latest'], (string)$a['latest']);
        return strcasecmp($a['name'], $b['name']);
    });
    return $out;
}

// ── Sync with the Space ────────────────────────────────────────────────

/**
 * Walk the Space and bring the index in line, in slices of $budget
 * seconds so no request runs into the host's time limit. Each pass marks
 * what it saw with a run number; when the walk ends, rows the run did not
 * see are files that were deleted in the Space, and go.
 *
 * Returns ['done' => bool, 'seen' => files indexed in this slice, 'run' => n].
 */
function gallery_sync(mysqli $conn, array $cfg, float $budget = 15.0): array {
    gallery_ensure_schema($conn);
    $started = microtime(true);
    $run = (int)gallery_setting($conn, 'gallery_sync_run');
    $token = gallery_setting($conn, 'gallery_sync_token');
    if (gallery_setting($conn, 'gallery_sync_active') !== '1') {
        $run++;
        $token = '';
        gallery_setting_set($conn, 'gallery_sync_run', (string)$run);
        gallery_setting_set($conn, 'gallery_sync_active', '1');
    }

    $root = $cfg['root'];
    $ins = $conn->prepare(
        'INSERT INTO gallery_items (okey, folder, name, kind, size, taken_at, seen_run)
         VALUES (?,?,?,?,?,?,?)
         ON DUPLICATE KEY UPDATE size = VALUES(size), seen_run = VALUES(seen_run)'
    );
    $mark = $conn->prepare('INSERT IGNORE INTO gallery_folders (path) VALUES (?)');
    $seen = 0;
    $done = false;
    while (true) {
        $page = spaces_list($cfg, $root, $token !== '' ? $token : null);
        foreach ($page['items'] as $it) {
            $key = $it['key'];
            if (!str_starts_with($key, $root) || $key === $root) continue;
            $rel = substr($key, strlen($root));
            if (str_ends_with($rel, '/')) {            // an empty "folder" object
                if (!str_starts_with($rel, GALLERY_THUMB_DIR)) { $mark->bind_param('s', $rel); $mark->execute(); }
                continue;
            }
            $isThumb = str_starts_with($rel, GALLERY_THUMB_DIR);
            $folder = $isThumb ? GALLERY_THUMB_DIR : gallery_folder_of($rel);
            $name = mb_substr(basename($rel), 0, 255);
            $kind = $isThumb ? 'thumb' : gallery_kind($name);
            $size = $it['size'];
            $when = date('Y-m-d H:i:s', $it['modified'] ?: time());
            $ins->bind_param('ssssisi', $key, $folder, $name, $kind, $size, $when, $run);
            $ins->execute();
            $seen++;
        }
        $token = (string)($page['next'] ?? '');
        if ($token === '') { $done = true; break; }
        if (microtime(true) - $started > $budget) break;
    }
    $ins->close();
    $mark->close();

    if ($done) {
        // Gone from the Space → gone from the library.
        $like = gallery_like($root);
        // Also anything outside the library folder, should it have changed.
        $s = $conn->prepare('DELETE FROM gallery_items WHERE seen_run <> ? OR okey NOT LIKE ?');
        $s->bind_param('is', $run, $like);
        $s->execute();
        $s->close();
        // Which files have a thumbnail, now that both lists are complete.
        $conn->query("UPDATE gallery_items SET has_thumb = 0 WHERE kind IN ('image','video')");
        $from = strlen($root) + 1;
        $s = $conn->prepare(
            "UPDATE gallery_items i JOIN gallery_items t
                ON t.kind = 'thumb' AND t.okey = CONCAT(?, ?, SUBSTRING(i.okey, ?), '.jpg')
               SET i.has_thumb = 1
             WHERE i.kind IN ('image','video')"
        );
        $dir = GALLERY_THUMB_DIR;
        $s->bind_param('ssi', $root, $dir, $from);
        $s->execute();
        $s->close();
        gallery_setting_set($conn, 'gallery_sync_active', '0');
        gallery_setting_set($conn, 'gallery_sync_token', '');
        gallery_setting_set($conn, 'gallery_synced_at', (string)time());
    } else {
        gallery_setting_set($conn, 'gallery_sync_token', $token);
    }
    return ['done' => $done, 'seen' => $seen, 'run' => $run];
}

/** Is a background sync due? (Never synced counts as due.) */
function gallery_sync_due(mysqli $conn): bool {
    if (gallery_setting($conn, 'gallery_sync_active') === '1') return true;
    return time() - (int)gallery_setting($conn, 'gallery_synced_at') > GALLERY_SYNC_EVERY;
}

/**
 * Make every file in a locked folder private in the Space, so its plain
 * address stops working. Files uploaded through the apps already are;
 * this is for ones that were there before. Time-boxed like the sync;
 * returns how many are still to do.
 */
function gallery_secure(mysqli $conn, array $cfg, string $path, float $budget = 18.0): int {
    $started = microtime(true);
    $like = gallery_like($path);
    $s = $conn->prepare("SELECT id, okey, has_thumb FROM gallery_items WHERE is_private = 0 AND kind <> 'thumb' AND folder LIKE ? LIMIT 500");
    $s->bind_param('s', $like);
    $s->execute();
    $rows = $s->get_result()->fetch_all(MYSQLI_ASSOC);
    $s->close();
    $upd = $conn->prepare('UPDATE gallery_items SET is_private = 1 WHERE id = ?');
    foreach ($rows as $r) {
        if (microtime(true) - $started > $budget) break;
        spaces_set_acl($cfg, (string)$r['okey'], 'private');
        if ((int)$r['has_thumb'] === 1) spaces_set_acl($cfg, gallery_thumb_key($cfg, (string)$r['okey']), 'private');
        $id = (int)$r['id'];
        $upd->bind_param('i', $id);
        $upd->execute();
    }
    $upd->close();
    $s = $conn->prepare("SELECT COUNT(*) FROM gallery_items WHERE is_private = 0 AND kind <> 'thumb' AND folder LIKE ?");
    $s->bind_param('s', $like);
    $s->execute();
    $left = (int)$s->get_result()->fetch_row()[0];
    $s->close();
    return $left;
}

// ── Previews ───────────────────────────────────────────────────────────

/** A file now has a preview in the Space: index it and mark the file. */
function gallery_record_thumb(mysqli $conn, array $cfg, string $okey, int $size): void {
    $thumbKey = gallery_thumb_key($cfg, $okey);
    $tn = mb_substr(basename($thumbKey), 0, 255);
    $tf = GALLERY_THUMB_DIR;
    $run = (int)gallery_setting($conn, 'gallery_sync_run');
    $s = $conn->prepare("INSERT INTO gallery_items (okey, folder, name, kind, size, taken_at, is_private, seen_run)
                         VALUES (?,?,?,'thumb',?,NOW(),1,?) ON DUPLICATE KEY UPDATE size = VALUES(size), seen_run = VALUES(seen_run)");
    $s->bind_param('sssii', $thumbKey, $tf, $tn, $size, $run);
    $s->execute();
    $s->close();
    $s = $conn->prepare('UPDATE gallery_items SET has_thumb = 1 WHERE okey = ?');
    $s->bind_param('s', $okey);
    $s->execute();
    $s->close();
}

/** Photos still without a preview that are worth trying (not ones that already failed twice). */
function gallery_thumbs_left(mysqli $conn): int {
    return (int)$conn->query("SELECT COUNT(*) FROM gallery_items WHERE kind = 'image' AND has_thumb = 0 AND thumb_tries < 2")->fetch_row()[0];
}

/**
 * A 480 px JPEG of a photo, straightened by its EXIF orientation, or null
 * when GD cannot read it (HEIC, a broken file) or it would not fit in memory.
 */
function gallery_shrink(string $bytes): ?string {
    if (!function_exists('imagecreatefromstring')) return null;
    $info = @getimagesizefromstring($bytes);
    if (!$info || $info[0] < 1 || $info[1] < 1) return null;
    [$w, $h] = $info;
    // Decoding takes about 5 bytes a pixel; do not let one huge photo take the request down.
    $limit = ini_get('memory_limit');
    $bytesLimit = $limit === '-1' ? PHP_INT_MAX : (int)$limit * (str_ends_with(strtoupper((string)$limit), 'G') ? 1 << 30 : (str_ends_with(strtoupper((string)$limit), 'M') ? 1 << 20 : 1));
    if (memory_get_usage() + $w * $h * 5 + 20 * 1048576 > $bytesLimit) return null;
    $src = @imagecreatefromstring($bytes);
    if (!$src) return null;
    if (($info[2] ?? 0) === IMAGETYPE_JPEG && function_exists('exif_read_data')) {
        $fp = fopen('php://memory', 'r+');
        fwrite($fp, $bytes);
        rewind($fp);
        $exif = @exif_read_data($fp);
        fclose($fp);
        $turn = [3 => 180, 6 => -90, 8 => 90][(int)($exif['Orientation'] ?? 1)] ?? 0;
        if ($turn !== 0) {
            $r = imagerotate($src, $turn, 0);
            if ($r) { imagedestroy($src); $src = $r; }
        }
    }
    $w = imagesx($src);
    $h = imagesy($src);
    $scale = min(1, 480 / max($w, $h));
    $tw = max(1, (int)round($w * $scale));
    $th = max(1, (int)round($h * $scale));
    $dst = imagecreatetruecolor($tw, $th);
    imagefill($dst, 0, 0, imagecolorallocate($dst, 255, 255, 255));   // transparent PNGs on white, not black
    imagecopyresampled($dst, $src, 0, 0, 0, 0, $tw, $th, $w, $h);
    imagedestroy($src);
    ob_start();
    imagejpeg($dst, null, 78);
    $jpeg = (string)ob_get_clean();
    imagedestroy($dst);
    return $jpeg !== '' ? $jpeg : null;
}

/**
 * Make previews for photos that came into the Space without one (all the
 * files that were there before the app, or added another way). Without a
 * preview the grid has to download every full-size photo, which is what
 * made a large library slow. Time-boxed; returns what is left.
 */
function gallery_make_thumbs(mysqli $conn, array $cfg, float $budget = 15.0): array {
    $started = microtime(true);
    @ini_set('memory_limit', '512M');
    $made = 0;
    $tries = $conn->prepare('UPDATE gallery_items SET thumb_tries = thumb_tries + 1 WHERE id = ?');
    while (microtime(true) - $started < $budget) {
        $rows = $conn->query("SELECT id, okey, size FROM gallery_items
                               WHERE kind = 'image' AND has_thumb = 0 AND thumb_tries < 2
                               ORDER BY taken_at DESC LIMIT 10")->fetch_all(MYSQLI_ASSOC);
        if (!$rows) break;
        foreach ($rows as $r) {
            if (microtime(true) - $started > $budget) break;
            $id = (int)$r['id'];
            $tries->bind_param('i', $id);
            $tries->execute();                       // counted first: a file that crashes GD is not retried for ever
            if ((int)$r['size'] > 40 * 1048576) { $conn->query("UPDATE gallery_items SET thumb_tries = 9 WHERE id = $id"); continue; }
            try {
                [$status, , $body] = spaces_request($cfg, 'GET', (string)$r['okey']);
                if ($status !== 200) continue;
                $jpeg = gallery_shrink($body);
                unset($body);
                if ($jpeg === null) { $conn->query("UPDATE gallery_items SET thumb_tries = 9 WHERE id = $id"); continue; }
                spaces_put($cfg, gallery_thumb_key($cfg, (string)$r['okey']), $jpeg, 'image/jpeg');
                gallery_record_thumb($conn, $cfg, (string)$r['okey'], strlen($jpeg));
                $made++;
            } catch (Throwable $e) {
                // Counted as a try above; the next round moves on.
            }
        }
    }
    $tries->close();
    return ['made' => $made, 'left' => gallery_thumbs_left($conn)];
}
