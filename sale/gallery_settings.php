<?php
/**
 * Photo library: connect the team's DigitalOcean Space.
 *
 * The photos and videos live in the Space; the web app and the Android
 * app browse it like a phone gallery (api/gallery.php). This page holds
 * the keys, checks them, lets the web app upload straight into the Space,
 * reads the Space into the library, and can take the lock off a folder
 * whose password nobody remembers.
 */
require 'config.php';
require_once __DIR__ . '/lib_gallery.php';
require_once __DIR__ . '/lib_push.php';
$me = require_login();
gallery_ensure_schema($conn);

$FIELDS = [
    'spaces_endpoint' => 'sgp1.digitaloceanspaces.com',
    'spaces_bucket'   => 'friendsmedia',
    'spaces_key'      => '',
    'spaces_root'     => '',
    'spaces_cdn'      => 'https://friendsmedia.sgp1.cdn.digitaloceanspaces.com',
];

$scheme = (!empty($_SERVER['HTTPS']) && $_SERVER['HTTPS'] !== 'off') ? 'https' : 'http';
$origin = $scheme . '://' . ($_SERVER['HTTP_HOST'] ?? 'sale.madeforu.co.in');

if ($_SERVER['REQUEST_METHOD'] === 'POST') {
    csrf_check();
    $action = $_POST['action'] ?? '';
    $continue = false;
    try {
        if ($action === 'save') {
            foreach ($FIELDS as $k => $default) {
                $v = trim((string)($_POST[$k] ?? ''));
                if ($k === 'spaces_endpoint') $v = rtrim(preg_replace('~^https?://~i', '', $v), '/');
                if ($k === 'spaces_bucket' && $v !== '' && !preg_match('/^[a-z0-9][a-z0-9.\-]{1,62}$/', $v)) {
                    throw new Exception('A Space name has only lower-case letters, digits, dots and dashes.');
                }
                gallery_setting_set($conn, $k, $v);
            }
            // Blank keeps the saved secret: it is never shown again.
            $secret = trim((string)($_POST['spaces_secret'] ?? ''));
            if ($secret !== '') gallery_setting_set($conn, 'spaces_secret', $secret);
            // A different place in the Space is a different library.
            // Paths in the library are relative to this folder, so what was
            // read from the old one means nothing now: start the index again.
            // Locked folders keep their passwords (a folder with the same
            // name inside the new one stays locked).
            if (($_POST['old_root'] ?? '') !== spaces_clean_root((string)($_POST['spaces_root'] ?? ''))) {
                $conn->query('DELETE FROM gallery_items');
                $conn->query('DELETE FROM gallery_folders WHERE password_hash IS NULL');
                $conn->query('DELETE FROM gallery_unlocks');
                gallery_setting_set($conn, 'gallery_sync_active', '0');
                gallery_setting_set($conn, 'gallery_sync_token', '');
                gallery_setting_set($conn, 'gallery_synced_at', '0');
            }
            flash('Saved. Press Test connection to check the keys.');
        } elseif ($action === 'test') {
            $cfg = spaces_config($conn);
            if (!$cfg) throw new Exception('Fill in the endpoint, the Space name and both keys first.');
            $page = spaces_list($cfg, $cfg['root'], null, 5);
            $where = $cfg['root'] === '' ? 'the whole Space' : 'the folder "' . rtrim($cfg['root'], '/') . '"';
            flash('Connected to ' . $cfg['bucket'] . '. The library uses ' . $where . ': '
                . (count($page['items']) ? 'files found.' : 'nothing in it yet (check the folder name if you expected files).'));
        } elseif ($action === 'cors') {
            $cfg = spaces_config($conn);
            if (!$cfg) throw new Exception('Save the keys first.');
            $origins = array_values(array_unique([$origin, 'https://sale.madeforu.co.in']));
            spaces_allow_origin($cfg, $origins);
            gallery_setting_set($conn, 'gallery_cors', implode(' ', $origins));
            flash('Done. The web app can now upload photos and videos straight into the Space.');
        } elseif ($action === 'sync') {
            $cfg = spaces_config($conn);
            if (!$cfg) throw new Exception('Save the keys first.');
            $got = $conn->query("SELECT GET_LOCK('gallery_sync', 20) l")->fetch_assoc();
            if ((int)($got['l'] ?? 0) !== 1) throw new Exception('A sync is already running. Try again in a minute.');
            $r = gallery_sync($conn, $cfg, 20.0);
            $conn->query("SELECT RELEASE_LOCK('gallery_sync')");
            if ($r['done']) {
                flash('The library is up to date.');
            } else {
                $continue = true;
                flash('Reading the Space… ' . number_format($r['seen']) . ' files in this round. Continuing…');
            }
        } elseif ($action === 'thumbs') {
            $cfg = spaces_config($conn);
            if (!$cfg) throw new Exception('Save the keys first.');
            $got = $conn->query("SELECT GET_LOCK('gallery_thumbs', 20) l")->fetch_assoc();
            if ((int)($got['l'] ?? 0) !== 1) throw new Exception('Previews are already being made. Try again in a minute.');
            $r = gallery_make_thumbs($conn, $cfg, 20.0);
            $conn->query("SELECT RELEASE_LOCK('gallery_thumbs')");
            if ($r['left'] > 0 && $r['made'] > 0) {
                $continue = 'thumbs';
                flash('Made ' . $r['made'] . ' previews in this round; ' . number_format($r['left']) . ' to go. Continuing…');
            } else {
                flash($r['left'] > 0 ? 'Done for now: ' . $r['left'] . ' photos could not be made smaller this time.' : 'Every photo has a preview.');
            }
        } elseif ($action === 'unlock_folder') {
            // For a folder whose password nobody remembers. Signed in to the
            // website = trusted partner, as everywhere else on this panel.
            $path = gallery_clean_folder((string)($_POST['path'] ?? ''));
            $s = $conn->prepare('UPDATE gallery_folders SET password_hash = NULL, locked_by = NULL WHERE path = ?');
            $s->bind_param('s', $path);
            $s->execute();
            $s->close();
            $s = $conn->prepare('DELETE FROM gallery_unlocks WHERE path = ?');
            $s->bind_param('s', $path);
            $s->execute();
            $s->close();
            flash('The lock on "' . rtrim($path, '/') . '" is removed.');
        }
    } catch (Throwable $e) {
        flash($e->getMessage(), 'error');
    }
    header('Location: gallery_settings.php' . ($continue === 'thumbs' ? '?thumbs=1' : ($continue ? '?continue=1' : '')));
    exit;
}

$vals = [];
foreach ($FIELDS as $k => $default) {
    $v = gallery_setting($conn, $k);
    $vals[$k] = $v !== '' ? $v : $default;
}
$hasSecret = gallery_setting($conn, 'spaces_secret') !== '';
$cfg = spaces_config($conn);
// The Space's top-level folders, so the library's folder is picked, not typed.
$topFolders = null;
if ($cfg) {
    try { $topFolders = spaces_top_folders($cfg); } catch (Throwable $e) { $topFolders = null; }
}
$curRoot = spaces_clean_root($vals['spaces_root']);
$stats = $conn->query("SELECT SUM(kind = 'image') photos, SUM(kind = 'video') videos, SUM(CASE WHEN kind IN ('image','video') THEN size ELSE 0 END) bytes FROM gallery_items")->fetch_assoc();
$synced = (int)gallery_setting($conn, 'gallery_synced_at');
$cors = gallery_setting($conn, 'gallery_cors');
$thumbsLeft = gallery_thumbs_left($conn);
$locked = $conn->query('SELECT f.path, a.name FROM gallery_folders f LEFT JOIN admins a ON a.id = f.locked_by WHERE f.password_hash IS NOT NULL ORDER BY f.path')->fetch_all(MYSQLI_ASSOC);
$flash = flash();

function gs_size(float $b): string {
    foreach (['B', 'KB', 'MB', 'GB', 'TB'] as $u) {
        if ($b < 1024 || $u === 'TB') return ($u === 'B' ? (int)$b : number_format($b, 1)) . ' ' . $u;
        $b /= 1024;
    }
    return '';
}
?>
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Photo library · Stall Orders</title>
<style>
  *{box-sizing:border-box;margin:0;padding:0}
  body{font-family:system-ui,-apple-system,"Segoe UI",sans-serif;background:#f4f5f7;color:#1c1e21;padding:16px;line-height:1.5}
  .card{background:#fff;border:1px solid #dfe1e5;border-radius:10px;padding:18px;margin-bottom:16px}
  .card h2{font-size:16px;font-weight:600;margin-bottom:6px}
  .hint{font-size:13px;color:#65676b;margin-bottom:12px}
  label{display:block;font-size:13px;color:#4b4f56;margin:10px 0 4px}
  input[type=text],input[type=password]{width:100%;padding:9px 10px;border:1px solid #ccd0d5;border-radius:6px;font-size:14px;font-family:inherit}
  .grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(240px,1fr));gap:0 16px}
  button{padding:9px 16px;border:1px solid #ccd0d5;border-radius:6px;background:#fff;font-size:14px;cursor:pointer;font-family:inherit}
  button:hover{background:#f0f2f5}
  .primary{background:#1877f2;color:#fff;border-color:#1877f2}
  .primary:hover{background:#166fe5}
  .row{display:flex;gap:8px;flex-wrap:wrap;margin-top:12px}
  .flash{padding:11px 14px;border-radius:8px;margin-bottom:16px;font-size:14px}
  .f-success{background:#e3f5eb;color:#1a7f4b;border:1px solid #b8e3ca}
  .f-error{background:#fdeceb;color:#c0392b;border:1px solid #f5c6c2}
  .stats{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:10px}
  .stat{border:1px solid #dfe1e5;border-radius:8px;padding:10px 12px;font-size:14px}
  .ok{color:#1a7f4b;font-weight:600} .no{color:#9a6300;font-weight:600}
  ol{padding-left:20px;font-size:14px} ol li{margin-bottom:6px}
  code{background:#f0f2f5;padding:1px 5px;border-radius:4px;font-size:13px}
  table{width:100%;border-collapse:collapse;font-size:14px} td{padding:8px 4px;border-top:1px solid #eef0f2}
</style>
</head>
<body>
<?php
  $PAGE  = 'gallery_settings';
  $TITLE = 'Photo library';
  require 'layout.php';
?>

  <?php if ($flash): ?><div class="flash f-<?= e($flash['type']) ?>"><?= e($flash['msg']) ?></div><?php endif; ?>

  <div class="card">
    <h2>Team photo library</h2>
    <p class="hint">Photos and videos in your DigitalOcean Space, for every partner: open <b>Photos</b> in the web app
      or the Android app to see them by folder or all together, play videos, add new ones, and lock a folder with a password.</p>
    <div class="stats">
      <div class="stat">Connection<br><?= $cfg ? '<span class="ok">✓ Keys saved</span>' : '<span class="no">Not set up</span>' ?></div>
      <div class="stat">Library shows<br><b><?= e($vals['spaces_bucket']) ?> / <?= $curRoot === '' ? 'everything' : e(rtrim($curRoot, '/')) ?></b></div>
      <div class="stat">Photos<br><b><?= number_format((int)($stats['photos'] ?? 0)) ?></b></div>
      <div class="stat">Videos<br><b><?= number_format((int)($stats['videos'] ?? 0)) ?></b></div>
      <div class="stat">Size<br><b><?= gs_size((float)($stats['bytes'] ?? 0)) ?></b></div>
      <div class="stat">Last read<br><?= $synced > 0 ? e(date('d M Y, H:i', $synced)) : '<span class="no">Never</span>' ?></div>
    </div>
  </div>

  <div class="card">
    <h2>1 · Spaces keys</h2>
    <p class="hint">In DigitalOcean open <b>API → Spaces Keys → Generate New Key</b> (give it access to this Space),
      and copy the key and the secret here. The secret is shown by DigitalOcean only once, and is never shown again here.</p>
    <form method="post"><?= csrf_field() ?>
      <input type="hidden" name="action" value="save">
      <input type="hidden" name="old_root" value="<?= e(spaces_clean_root($vals['spaces_root'])) ?>">
      <div class="grid">
        <div><label>Endpoint (region)</label>
          <input type="text" name="spaces_endpoint" value="<?= e($vals['spaces_endpoint']) ?>" placeholder="sgp1.digitaloceanspaces.com"></div>
        <div><label>Space name</label>
          <input type="text" name="spaces_bucket" value="<?= e($vals['spaces_bucket']) ?>" placeholder="friendsmedia"></div>
        <div><label>Access key</label>
          <input type="text" name="spaces_key" value="<?= e($vals['spaces_key']) ?>" autocomplete="off" placeholder="DO00…"></div>
        <div><label>Secret key <?= $hasSecret ? '<span class="ok">(saved — leave blank to keep)</span>' : '' ?></label>
          <input type="password" name="spaces_secret" value="" autocomplete="new-password" placeholder="<?= $hasSecret ? '••••••••' : 'paste the secret' ?>"></div>
        <div><label>Library folder — only this folder of the Space is shown, and new photos and folders go into it</label>
          <?php if ($topFolders !== null): ?>
            <?php if ($curRoot !== '' && !in_array($curRoot, $topFolders, true)) $topFolders[] = $curRoot; ?>
            <select name="spaces_root" style="width:100%;padding:9px 10px;border:1px solid #ccd0d5;border-radius:6px;font-size:14px;font-family:inherit;background:#fff">
              <option value="" <?= $curRoot === '' ? 'selected' : '' ?>>The whole Space (every folder)</option>
              <?php foreach ($topFolders as $f): ?>
                <option value="<?= e(rtrim($f, '/')) ?>" <?= $f === $curRoot ? 'selected' : '' ?>><?= e($vals['spaces_bucket'] . ' / ' . rtrim($f, '/')) ?></option>
              <?php endforeach; ?>
            </select>
          <?php else: ?>
            <input type="text" name="spaces_root" value="<?= e($vals['spaces_root']) ?>" placeholder="e.g. friendsmedia">
          <?php endif; ?></div>
        <div><label>CDN address <span style="color:#8a8d91">(for reference)</span></label>
          <input type="text" name="spaces_cdn" value="<?= e($vals['spaces_cdn']) ?>"></div>
      </div>
      <div class="row"><button class="primary">Save</button></div>
    </form>
    <?php if ($cfg): ?>
      <form method="post" class="row"><?= csrf_field() ?><input type="hidden" name="action" value="test"><button>Test connection</button></form>
    <?php endif; ?>
  </div>

  <?php if ($cfg): ?>
  <div class="card">
    <h2>2 · Let the web app upload</h2>
    <p class="hint">Uploads go from the phone straight into the Space, so large videos do not pass through this server.
      Browsers only allow that once the Space says this site may. One click sets it (the Android app does not need it).</p>
    <p class="hint">Now allowed: <?= $cors !== '' ? '<span class="ok">' . e($cors) . '</span>' : '<span class="no">not yet</span>' ?></p>
    <form method="post"><?= csrf_field() ?><input type="hidden" name="action" value="cors">
      <button class="primary">Allow uploads from <?= e($origin) ?></button></form>
  </div>

  <div class="card">
    <h2>3 · Read the Space</h2>
    <p class="hint">Reads every file in the Space into the library. Needed once at the start; after that the apps keep it
      up to date themselves, and anything added to the Space some other way appears within about 10 minutes.</p>
    <form method="post" id="syncform"><?= csrf_field() ?><input type="hidden" name="action" value="sync">
      <button class="primary">Read the Space now</button></form>
  </div>

  <div class="card">
    <h2>4 · Previews (makes the apps fast)</h2>
    <p class="hint">The apps show a small preview of each photo in the grid and open the full photo only when tapped.
      Photos added from the apps come with one; photos that were in the Space before need one made. The server does
      this by itself in the background a little at a time, or all at once here. Video previews are made by the apps as they show them.</p>
    <p class="hint">Photos still without a preview: <b><?= number_format($thumbsLeft) ?></b></p>
    <?php if ($thumbsLeft > 0): ?>
    <form method="post" id="thumbform"><?= csrf_field() ?><input type="hidden" name="action" value="thumbs">
      <button class="primary">Make previews now</button></form>
    <?php endif; ?>
  </div>

  <div class="card">
    <h2>Locked folders</h2>
    <p class="hint">A partner can lock a folder with a password from the app. If the password is forgotten, take the lock off here;
      the folder can then be locked again with a new one.</p>
    <?php if (!$locked): ?>
      <p class="hint" style="margin:0">No folder is locked.</p>
    <?php else: ?>
      <table>
        <?php foreach ($locked as $f): ?>
          <tr><td>🔒 <?= e(rtrim($f['path'], '/')) ?><?= $f['name'] ? ' <span style="color:#8a8d91">· locked by ' . e($f['name']) . '</span>' : '' ?></td>
            <td style="text-align:right">
              <form method="post" onsubmit="return confirm('Take the lock off this folder? Everyone will be able to open it.')"><?= csrf_field() ?>
                <input type="hidden" name="action" value="unlock_folder"><input type="hidden" name="path" value="<?= e($f['path']) ?>">
                <button>Remove lock</button></form></td></tr>
        <?php endforeach; ?>
      </table>
    <?php endif; ?>
  </div>
  <?php endif; ?>

  <div class="card">
    <h2>Good to know</h2>
    <ol>
      <li>Photos and videos added from the apps are <b>private</b> in the Space: they open only through the app's links,
        which expire after a few hours. Locking a folder also makes its older files private.</li>
      <li>In DigitalOcean, set the Space's <b>File Listing</b> to <b>Restricted</b>, so nobody can list its files from outside.</li>
      <li>Each file can be up to 2 GB. Videos play in the app; photos open full size and can be shared with a 7-day link.</li>
    </ol>
  </div>

<?php if (isset($_GET['thumbs']) && $thumbsLeft > 0): ?>
<script>setTimeout(function () { var f = document.getElementById('thumbform'); if (f) f.submit(); }, 400);</script>
<?php endif; ?>
<?php if (isset($_GET['continue'])): ?>
<script>setTimeout(function () { document.getElementById('syncform').submit(); }, 400);</script>
<?php endif; ?>
<?php require 'layout_end.php'; ?>
