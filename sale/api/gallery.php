<?php
/**
 * The team photo library (lib_gallery.php), for the web app and the
 * Android app. Every signed-in partner can see and add to it.
 *
 *   GET  status                    set up? synced? counts
 *   POST sync                      walk the Space for up to ~15 s; call
 *                                  again while done = false
 *   GET  folder   {path}           a folder: its sub-folders and the first
 *                                  page of its photos and videos
 *   GET  items    {path?, kind?, after?}
 *                                  a page of files, newest first; without
 *                                  path, the whole library ("All photos")
 *   POST create_folder {parent, name}
 *   POST delete_folder {path}      only an empty one
 *   POST upload_url {folder, name, type, size}
 *                                  where to PUT the file (and its thumbnail)
 *                                  straight into the Space
 *   POST added {key, thumb, taken_at, width, height}
 *                                  the upload finished: index it
 *   POST delete {id}
 *   POST share {id}                a link anyone can open for 7 days
 *   POST lock {path, password}     give a folder a password
 *   POST secure {path}             make a locked folder's older files
 *                                  private; call while remaining > 0
 *   POST unlock {path, password}   open it on this device for 30 minutes
 *   POST relock {path}             close it again on this device
 *   POST change_password {path, password, new_password}
 *   POST remove_lock {path, password}
 */
declare(strict_types=1);
require __DIR__ . '/_bootstrap.php';
require_once __DIR__ . '/../lib_gallery.php';

$me = api_require_auth($conn);
gallery_ensure_schema($conn);
$cfg = spaces_config($conn);

/** The Space settings, or a message the app can show. */
function gallery_cfg(?array $cfg): array {
    if ($cfg === null) {
        throw new ApiInputError('The photo library is not set up yet: on the website open Photo library and enter the Spaces keys.');
    }
    return $cfg;
}

function gallery_path_in(string $key = 'path'): string {
    return gallery_clean_folder(api_str($key));
}

/** Refuse when a locked folder this device has not opened stands in the way. */
function gallery_need_open(mysqli $conn, array $me, string $folder): array {
    $hidden = gallery_hidden($conn, (int)$me['token_id']);
    $block = gallery_blocking_lock($folder, $hidden);
    if ($block !== null) {
        api_fail(423, 'locked', 'The folder "' . rtrim($block, '/') . '" is locked. Enter its password first.', ['locked_path' => $block]);
    }
    return $hidden;
}

function gallery_item_by_id(mysqli $conn, int $id): array {
    $s = $conn->prepare("SELECT * FROM gallery_items WHERE id = ? AND kind <> 'thumb'");
    $s->bind_param('i', $id);
    $s->execute();
    $row = $s->get_result()->fetch_assoc();
    $s->close();
    if (!$row) api_fail(404, 'not_found', 'That photo is no longer in the library.');
    return $row;
}

function gallery_check_password(array $folder, string $password): void {
    if ($password === '' || !password_verify($password, (string)$folder['password_hash'])) {
        usleep(700000);   // slows guessing
        throw new ApiInputError('That password is not right.');
    }
}

function gallery_open_for(mysqli $conn, int $tokenId, string $path): void {
    $s = $conn->prepare('DELETE FROM gallery_unlocks WHERE token_id = ? AND path = ?');
    $s->bind_param('is', $tokenId, $path);
    $s->execute();
    $s->close();
    $mins = GALLERY_UNLOCK_MIN;
    $s = $conn->prepare("INSERT INTO gallery_unlocks (token_id, path, expires_at) VALUES (?, ?, NOW() + INTERVAL $mins MINUTE)");
    $s->bind_param('is', $tokenId, $path);
    $s->execute();
    $s->close();
}

function gallery_new_password(string $key = 'password'): string {
    $p = api_str($key);
    if (mb_strlen($p) < 4) throw new ApiInputError('Use a password of at least 4 characters.');
    if (mb_strlen($p) > 100) throw new ApiInputError('That password is too long.');
    return $p;
}

/**
 * Keep the index fresh without anyone waiting for it: after a reply has
 * gone out, spend a few seconds walking the Space if a sync is due.
 */
function gallery_background_sync(mysqli $conn, ?array $cfg): void {
    if ($cfg === null) return;
    $sync = gallery_sync_due($conn);
    // Not syncing: use the time to make previews for photos that have none.
    if (!$sync && gallery_thumbs_left($conn) === 0) return;
    register_shutdown_function(function () use ($conn, $cfg, $sync) {
        if (function_exists('litespeed_finish_request')) litespeed_finish_request();
        elseif (function_exists('fastcgi_finish_request')) fastcgi_finish_request();
        try {
            $lock = $sync ? 'gallery_sync' : 'gallery_thumbs';
            $got = $conn->query("SELECT GET_LOCK('$lock', 0) l")->fetch_assoc();
            if ((int)($got['l'] ?? 0) !== 1) return;
            if ($sync) gallery_sync($conn, $cfg, 8.0);
            else gallery_make_thumbs($conn, $cfg, 10.0);
            $conn->query("SELECT RELEASE_LOCK('$lock')");
        } catch (Throwable $e) {
            // A background refresh failing must never reach the user; the
            // Photo library page shows sync errors when run by hand.
        }
    });
}

api_dispatch([
    'status' => function () use ($conn, $cfg) {
        $counts = $conn->query("SELECT SUM(kind = 'image') photos, SUM(kind = 'video') videos FROM gallery_items")->fetch_assoc();
        $synced = (int)gallery_setting($conn, 'gallery_synced_at');
        api_ok([
            'ready'     => $cfg !== null,
            'synced_at' => $synced > 0 ? date('Y-m-d H:i:s', $synced) : null,
            'syncing'   => gallery_setting($conn, 'gallery_sync_active') === '1',
            'photos'    => (int)($counts['photos'] ?? 0),
            'videos'    => (int)($counts['videos'] ?? 0),
            'max_upload' => GALLERY_MAX_UPLOAD,
            'thumbs_left' => gallery_thumbs_left($conn),
        ]);
    },

    'sync' => function () use ($conn, $cfg) {
        $cfg = gallery_cfg($cfg);
        $got = $conn->query("SELECT GET_LOCK('gallery_sync', 20) l")->fetch_assoc();
        if ((int)($got['l'] ?? 0) !== 1) api_ok(['done' => false, 'seen' => 0, 'message' => 'Already syncing.']);
        try {
            $r = gallery_sync($conn, $cfg, 15.0);
        } finally {
            $conn->query("SELECT RELEASE_LOCK('gallery_sync')");
        }
        $n = (int)$conn->query("SELECT COUNT(*) FROM gallery_items WHERE kind IN ('image','video')")->fetch_row()[0];
        api_ok($r + ['total' => $n]);
    },

    'folder' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $path = gallery_path_in();
        if (!gallery_folder_exists($conn, $path)) api_fail(404, 'not_found', 'That folder is not in the library any more.');
        $hidden = gallery_need_open($conn, $me, $path);
        $row = $path === '' ? null : gallery_folder_row($conn, $path);
        $crumbs = [];
        $acc = '';
        foreach (array_filter(explode('/', $path)) as $part) {
            $acc .= $part . '/';
            $crumbs[] = ['name' => $part, 'path' => $acc];
        }
        $page = gallery_page($conn, $cfg, $hidden, $path, api_str('kind'), '');
        gallery_background_sync($conn, $cfg);   // runs after the reply has gone
        api_ok([
            'path'    => $path,
            'name'    => $path === '' ? 'Library' : basename(rtrim($path, '/')),
            'crumbs'  => $crumbs,
            'locked'  => $row !== null && $row['password_hash'] !== null,
            'folders' => gallery_subfolders($conn, $cfg, $path, $hidden, gallery_locked($conn)),
            'items'   => $page['items'],
            'next'    => $page['next'],
        ]);
    },

    'items' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $raw = api_str('path', '*');
        $folder = $raw === '*' ? null : gallery_clean_folder($raw);
        $hidden = $folder === null ? gallery_hidden($conn, (int)$me['token_id']) : gallery_need_open($conn, $me, $folder);
        if ($folder === null && api_str('after') === '') gallery_background_sync($conn, $cfg);
        api_ok(gallery_page($conn, $cfg, $hidden, $folder, api_str('kind'), api_str('after')));
    },

    'create_folder' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $parent = gallery_path_in('parent');
        gallery_need_open($conn, $me, $parent);
        $name = gallery_clean_name(api_str('name'), 80);
        if (api_str('name') === '' || $name === 'file') throw new ApiInputError('Give the folder a name.');
        if (str_starts_with($name, '.')) throw new ApiInputError('A folder name cannot start with a dot.');
        $path = $parent . $name . '/';
        if (gallery_folder_exists($conn, $path)) throw new ApiInputError('There is already a folder called "' . $name . '" here.');
        // An empty object ending in "/" is how S3 tools show an empty folder.
        spaces_put($cfg, $cfg['root'] . $path);
        $uid = (int)$me['id'];
        $s = $conn->prepare('INSERT IGNORE INTO gallery_folders (path, created_by) VALUES (?, ?)');
        $s->bind_param('si', $path, $uid);
        $s->execute();
        $s->close();
        api_ok(['path' => $path, 'message' => 'Folder "' . $name . '" created.']);
    },

    'delete_folder' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $path = gallery_path_in();
        if ($path === '') throw new ApiInputError('Choose a folder.');
        gallery_need_open($conn, $me, $path);
        $like = gallery_like($path);
        $s = $conn->prepare("SELECT COUNT(*) FROM gallery_items WHERE kind <> 'thumb' AND folder LIKE ?");
        $s->bind_param('s', $like);
        $s->execute();
        $n = (int)$s->get_result()->fetch_row()[0];
        $s->close();
        if ($n > 0) throw new ApiInputError('Only an empty folder can be deleted. This one still has ' . $n . ' file' . ($n === 1 ? '' : 's') . '.');
        $s = $conn->prepare('SELECT COUNT(*) FROM gallery_folders WHERE path LIKE ? AND path <> ?');
        $s->bind_param('ss', $like, $path);
        $s->execute();
        $inner = (int)$s->get_result()->fetch_row()[0];
        $s->close();
        if ($inner > 0) throw new ApiInputError('Delete the folders inside it first.');
        spaces_delete($cfg, $cfg['root'] . $path);
        $s = $conn->prepare('DELETE FROM gallery_folders WHERE path = ?');
        $s->bind_param('s', $path);
        $s->execute();
        $s->close();
        api_ok(['message' => 'Folder deleted.']);
    },

    'upload_url' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $folder = gallery_path_in('folder');
        if (!gallery_folder_exists($conn, $folder)) throw new ApiInputError('That folder is not in the library any more.');
        gallery_need_open($conn, $me, $folder);
        $type = substr(api_str('type'), 0, 100);
        $size = (int)api_in('size', 0);
        $orig = api_str('name', 'file');
        if (gallery_kind($orig, $type) === 'other') throw new ApiInputError('Only photos and videos can be added.');
        if ($size > GALLERY_MAX_UPLOAD) throw new ApiInputError('That file is larger than 2 GB.');

        // Keep the phone's own name; add " (2)", " (3)"… if it is taken.
        $ext = strtolower(pathinfo($orig, PATHINFO_EXTENSION));
        $base = gallery_clean_name(pathinfo($orig, PATHINFO_FILENAME), 100);
        $ext = preg_match('/^[a-z0-9]{1,5}$/', $ext) ? '.' . $ext : '';
        $check = $conn->prepare('SELECT 1 FROM gallery_items WHERE okey = ?');
        $name = $base . $ext;
        for ($n = 2; ; $n++) {
            $key = $cfg['root'] . $folder . $name;
            $check->bind_param('s', $key);
            $check->execute();
            if (!$check->get_result()->fetch_row()) break;
            $name = $base . ' (' . $n . ')' . $ext;
            if ($n > 500) { $name = $base . '-' . bin2hex(random_bytes(3)) . $ext; }
        }
        $check->close();
        $thumbKey = gallery_thumb_key($cfg, $key);
        api_ok([
            'key'           => $key,
            'name'          => $name,
            'put_url'       => spaces_presign($cfg, 'PUT', $key, 3600),
            'thumb_put_url' => spaces_presign($cfg, 'PUT', $thumbKey, 3600),
        ]);
    },

    'added' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $key = api_str('key');
        if ($key === '' || !str_starts_with($key, $cfg['root']) || str_contains($key, '..')) throw new ApiInputError('That upload is not in the library.');
        $rel = substr($key, strlen($cfg['root']));
        if (str_starts_with($rel, GALLERY_THUMB_DIR)) throw new ApiInputError('That upload is not in the library.');
        $folder = gallery_folder_of($rel);
        gallery_need_open($conn, $me, $folder);
        $head = spaces_head($cfg, $key);
        if ($head === null) throw new ApiInputError('The file did not reach the library. Try the upload again.');

        $name = mb_substr(basename($rel), 0, 255);
        $kind = gallery_kind($name, $head['type']);
        // When it was taken, as the phone knows it (the file's date), so it
        // sorts among the other photos of that day — not when it was added.
        $takenMs = (int)api_in('taken_at', 0);
        $taken = ($takenMs > 946684800000 && $takenMs < (time() + 86400) * 1000) ? intdiv($takenMs, 1000) : time();
        $when = date('Y-m-d H:i:s', $taken);
        $w = api_int('width') ?: null;
        $h = api_int('height') ?: null;
        $uid = (int)$me['id'];
        $run = (int)gallery_setting($conn, 'gallery_sync_run');
        $mime = substr($head['type'], 0, 100);
        $size = $head['size'];
        $hasThumb = 0;
        $thumbKey = gallery_thumb_key($cfg, $key);
        if (api_bool('thumb')) {
            $th = spaces_head($cfg, $thumbKey);
            if ($th !== null) {
                $hasThumb = 1;
                $tn = mb_substr(basename($thumbKey), 0, 255);
                $tf = GALLERY_THUMB_DIR;
                $ts = $th['size'];
                $s = $conn->prepare("INSERT INTO gallery_items (okey, folder, name, kind, size, taken_at, is_private, seen_run)
                                     VALUES (?,?,?,'thumb',?,NOW(),1,?) ON DUPLICATE KEY UPDATE size = VALUES(size), seen_run = VALUES(seen_run)");
                $s->bind_param('sssii', $thumbKey, $tf, $tn, $ts, $run);
                $s->execute();
                $s->close();
            }
        }
        $s = $conn->prepare(
            'INSERT INTO gallery_items (okey, folder, name, kind, mime, size, taken_at, has_thumb, is_private, width, height, uploaded_by, seen_run)
             VALUES (?,?,?,?,?,?,?,?,1,?,?,?,?)
             ON DUPLICATE KEY UPDATE size = VALUES(size), mime = VALUES(mime), has_thumb = VALUES(has_thumb),
                                     is_private = 1, seen_run = VALUES(seen_run)'
        );
        $s->bind_param('sssssisiiiii', $key, $folder, $name, $kind, $mime, $size, $when, $hasThumb, $w, $h, $uid, $run);
        $s->execute();
        $s->close();
        $row = $conn->query('SELECT * FROM gallery_items WHERE okey = \'' . $conn->real_escape_string($key) . '\'')->fetch_assoc();
        api_ok(['item' => gallery_item_out($cfg, $row, gallery_admin_names($conn)), 'message' => 'Added ' . $name . '.']);
    },

    // A preview for a file that has none, made by the app that is showing
    // it (a video's frame, which the server cannot take): where to put it…
    'thumb_url' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $row = gallery_item_by_id($conn, api_int('id'));
        gallery_need_open($conn, $me, (string)$row['folder']);
        if ((int)$row['has_thumb'] === 1) api_ok(['put_url' => null]);
        api_ok(['put_url' => spaces_presign($cfg, 'PUT', gallery_thumb_key($cfg, (string)$row['okey']), 900)]);
    },

    // …and that it is there.
    'thumb_done' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $row = gallery_item_by_id($conn, api_int('id'));
        gallery_need_open($conn, $me, (string)$row['folder']);
        $head = spaces_head($cfg, gallery_thumb_key($cfg, (string)$row['okey']));
        if ($head === null || $head['size'] < 100) throw new ApiInputError('The preview did not arrive.');
        gallery_record_thumb($conn, $cfg, (string)$row['okey'], $head['size']);
        $fresh = gallery_item_by_id($conn, (int)$row['id']);
        api_ok(['thumb' => gallery_item_out($cfg, $fresh)['thumb']]);
    },

    'delete' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $row = gallery_item_by_id($conn, api_int('id'));
        gallery_need_open($conn, $me, (string)$row['folder']);
        spaces_delete($cfg, (string)$row['okey']);
        $thumb = gallery_thumb_key($cfg, (string)$row['okey']);
        if ((int)$row['has_thumb'] === 1) spaces_delete($cfg, $thumb);
        $s = $conn->prepare('DELETE FROM gallery_items WHERE okey IN (?, ?)');
        $okey = (string)$row['okey'];
        $s->bind_param('ss', $okey, $thumb);
        $s->execute();
        $s->close();
        api_ok(['message' => 'Deleted ' . $row['name'] . '.']);
    },

    'share' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $row = gallery_item_by_id($conn, api_int('id'));
        gallery_need_open($conn, $me, (string)$row['folder']);
        api_ok([
            'url'     => spaces_presign($cfg, 'GET', (string)$row['okey'], 7 * 86400),
            'download' => gallery_link($cfg, (string)$row['okey'], (string)$row['name']),
            'message' => 'Anyone with this link can open it for 7 days.',
        ]);
    },

    'lock' => function () use ($conn, $cfg, $me) {
        gallery_cfg($cfg);
        $path = gallery_path_in();
        if ($path === '') throw new ApiInputError('Choose a folder to lock.');
        if (!gallery_folder_exists($conn, $path)) throw new ApiInputError('That folder is not in the library any more.');
        gallery_need_open($conn, $me, $path);
        $row = gallery_folder_row($conn, $path);
        if ($row && $row['password_hash'] !== null) throw new ApiInputError('This folder is already locked.');
        $hash = password_hash(gallery_new_password(), PASSWORD_DEFAULT);
        $uid = (int)$me['id'];
        if ($row) {
            $s = $conn->prepare('UPDATE gallery_folders SET password_hash = ?, locked_by = ? WHERE path = ?');
            $s->bind_param('sis', $hash, $uid, $path);
        } else {
            $s = $conn->prepare('INSERT INTO gallery_folders (path, password_hash, locked_by, created_by) VALUES (?,?,?,?)');
            $s->bind_param('ssii', $path, $hash, $uid, $uid);
        }
        $s->execute();
        $s->close();
        // Whoever locked it keeps it open on this phone for now.
        gallery_open_for($conn, (int)$me['token_id'], $path);
        api_ok(['message' => 'Folder locked. Anyone opening it now needs the password.']);
    },

    'secure' => function () use ($conn, $cfg, $me) {
        $cfg = gallery_cfg($cfg);
        $path = gallery_path_in();
        gallery_need_open($conn, $me, $path);
        api_ok(['remaining' => gallery_secure($conn, $cfg, $path)]);
    },

    'unlock' => function () use ($conn, $me) {
        $path = gallery_path_in();
        $row = gallery_folder_row($conn, $path);
        if (!$row || $row['password_hash'] === null) api_ok(['message' => 'This folder is not locked.']);
        gallery_check_password($row, api_str('password'));
        gallery_open_for($conn, (int)$me['token_id'], $path);
        api_ok(['message' => 'Unlocked for ' . GALLERY_UNLOCK_MIN . ' minutes on this device.']);
    },

    'relock' => function () use ($conn, $me) {
        $path = gallery_path_in();
        $tid = (int)$me['token_id'];
        $like = gallery_like($path);
        $s = $conn->prepare('DELETE FROM gallery_unlocks WHERE token_id = ? AND path LIKE ?');
        $s->bind_param('is', $tid, $like);
        $s->execute();
        $s->close();
        api_ok(['message' => 'Locked again on this device.']);
    },

    'change_password' => function () use ($conn) {
        $path = gallery_path_in();
        $row = gallery_folder_row($conn, $path);
        if (!$row || $row['password_hash'] === null) throw new ApiInputError('This folder is not locked.');
        gallery_check_password($row, api_str('password'));
        $hash = password_hash(gallery_new_password('new_password'), PASSWORD_DEFAULT);
        $s = $conn->prepare('UPDATE gallery_folders SET password_hash = ? WHERE path = ?');
        $s->bind_param('ss', $hash, $path);
        $s->execute();
        $s->close();
        // Everyone who had it open has to use the new password.
        $s = $conn->prepare('DELETE FROM gallery_unlocks WHERE path = ?');
        $s->bind_param('s', $path);
        $s->execute();
        $s->close();
        api_ok(['message' => 'Password changed.']);
    },

    'remove_lock' => function () use ($conn) {
        $path = gallery_path_in();
        $row = gallery_folder_row($conn, $path);
        if (!$row || $row['password_hash'] === null) throw new ApiInputError('This folder is not locked.');
        gallery_check_password($row, api_str('password'));
        $s = $conn->prepare('UPDATE gallery_folders SET password_hash = NULL, locked_by = NULL WHERE path = ?');
        $s->bind_param('s', $path);
        $s->execute();
        $s->close();
        $s = $conn->prepare('DELETE FROM gallery_unlocks WHERE path = ?');
        $s->bind_param('s', $path);
        $s->execute();
        $s->close();
        api_ok(['message' => 'The lock is removed. Everyone can open this folder now.']);
    },
], $me);
