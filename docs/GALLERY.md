# Team photo library

Photos and videos kept in the DigitalOcean Space **friendsmedia** (sgp1), for
every partner, in the web app (**Photos** on Home) and the Android app
(**Team photos** on Home). It works like a phone's gallery:

- **Photos**: every photo and video, newest first, grouped by day. Filter to
  photos or videos only.
- **Folders**: albums with a cover and a count. Folders can hold folders.
- **Viewer**: full screen. Swipe or use the arrows to move, play videos,
  share a 7-day link, download, see details, delete.
- **Add**: pick several photos and videos at once. Each goes from the phone
  **straight into the Space** with a progress bar. They never pass through
  the Hostinger server, so a large video is fine (up to 2 GB a file). The app
  makes a small preview of each, so the grid loads fast.
- **Lock a folder**: give it a password. Without the password its photos
  don't show, not even under All photos. With it, the folder stays open on
  that phone for 30 minutes, or until **Lock now**. The password can be
  changed or removed by anyone who knows it. If it's forgotten, the website
  can remove the lock.

## Setting it up (once)

1. Upload the `sale/` folder as usual.
2. In DigitalOcean: **API → Spaces Keys → Generate New Key**. Copy the key
   and the secret; the secret is shown only once.
3. On the website: **Photo library** (left menu).
   1. Enter the endpoint `sgp1.digitaloceanspaces.com`, the Space name
      `friendsmedia`, the key and the secret. **Save**, then **Test
      connection**.
   2. Press **Allow uploads from https://sale.madeforu.co.in**. This lets the
      web app upload into the Space (a CORS rule on the Space). The Android
      app doesn't need it.
   3. Press **Read the Space now**. It reads every file already in the Space;
      a big Space takes a few rounds, and the page continues by itself.
4. In DigitalOcean, set the Space's **File Listing** to **Restricted**.

Optional: **Library folder in the Space**. Leave it blank to use the whole
Space, or name a folder (e.g. `Team photos`) to keep the library inside it.

## How it works

- `sale/lib_spaces.php` talks to Spaces with AWS Signature V4 (no SDK). Its
  pre-signed links were checked byte for byte against Amazon's own SDK.
- `sale/lib_gallery.php` keeps an index of the Space in the database
  (`gallery_items`, `gallery_folders`, `gallery_unlocks`), so "all photos,
  newest first" is one quick query. The index is refreshed in the
  background at most every 10 minutes, after a reply has already gone out,
  so files added to the Space another way (DigitalOcean's website, another
  tool) appear by themselves. Files deleted that way disappear too.
- `sale/api/gallery.php` is what both apps call.
- Every photo is shown through a link that **expires** (6 hours), and files
  uploaded from the apps are **private** in the Space. So a locked folder's
  photos can't be opened by guessing their address. Locking a folder also
  makes the files that were already in it private.
- Previews live in the Space under `.thumbs/` and are made by the app that
  uploads the file.

The tables are created automatically on first use; they are also in
`db_schema.sql`, so **Update database** can add them.
