/* === MAHA ERP GOOGLE DRIVE SYNC + AUTO-BACKUP + APP AUTO-UPDATER (Code.gs) === */
var SECRET_TOKEN     = "MahaERP2026";
var FOLDER_NAME      = "MahaERP_Cloud_Sync";
var APP_HTML_NAME    = "app_index.html"; // इसी नाम से अपनी लेटेस्ट index.html Drive फ़ोल्डर में अपलोड करें
var KEEP_BACKUP_DAYS = 15;               // 15 दिन से पुराने डेली बैकअप अपने आप Trash हो जाएँगे

function getFolder_() {
  var it = DriveApp.getFoldersByName(FOLDER_NAME);
  return it.hasNext() ? it.next() : DriveApp.createFolder(FOLDER_NAME);
}

function writeJson_(folder, name, text) {
  var it = folder.getFilesByName(name);
  if (it.hasNext()) {
    it.next().setContent(text);
    while (it.hasNext()) { it.next().setTrashed(true); }
  } else {
    folder.createFile(name, text, MimeType.PLAIN_TEXT);
  }
}

function readJson_(folder, name) {
  var it = folder.getFilesByName(name);
  return it.hasNext() ? JSON.parse(it.next().getBlob().getDataAsString()) : null;
}

function findLatestAppFile_(folder) {
  var names = [APP_HTML_NAME, "index.html"];
  var best = null;
  for (var i = 0; i < names.length; i++) {
    var it = folder.getFilesByName(names[i]);
    while (it.hasNext()) {
      var f = it.next();
      if (!best || f.getLastUpdated().getTime() > best.getLastUpdated().getTime()) {
        best = f;
      }
    }
  }
  return best;
}

function cleanupOldBackups_(folder) {
  var cutoff = new Date();
  cutoff.setDate(cutoff.getDate() - KEEP_BACKUP_DAYS);
  var files = folder.getFiles();
  while (files.hasNext()) {
    var f = files.next();
    var nm = f.getName();
    if (nm.indexOf("Backup_") === 0 && f.getLastUpdated() < cutoff) {
      f.setTrashed(true);
    }
  }
}

function jsonOut_(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj)).setMimeType(ContentService.MimeType.JSON);
}

function doGet(e) {
  try {
    var p = (e && e.parameter) || {};
    if (SECRET_TOKEN && p.token !== SECRET_TOKEN) return jsonOut_({ error: "Invalid Token" });

    var action = String(p.action || "sync_get");
    var folder = getFolder_();

    // 1) App Update Check: returns latest modified timestamp (version)
    if (action === "app_meta") {
      var appFile = findLatestAppFile_(folder);
      if (!appFile) return jsonOut_({ ok: false, error: "app_index.html not found in MahaERP_Cloud_Sync" });
      return jsonOut_({
        ok: true,
        name: appFile.getName(),
        version: String(appFile.getLastUpdated().getTime()),
        updatedAt: appFile.getLastUpdated().toISOString(),
        size: appFile.getSize()
      });
    }

    // 2) App Update Download: returns full HTML text
    if (action === "app_html") {
      var htmlFile = findLatestAppFile_(folder);
      if (!htmlFile) return ContentService.createTextOutput("NOT_FOUND").setMimeType(ContentService.MimeType.TEXT);
      return ContentService.createTextOutput(htmlFile.getBlob().getDataAsString("UTF-8"))
        .setMimeType(ContentService.MimeType.TEXT);
    }

    // 2b) Dedicated Mobile Android App Update Check (mobile_index.html — separate from PC app_index.html)
    if (action === "mobile_meta") {
      var mIt = folder.getFilesByName("mobile_index.html");
      var mFile = null;
      while (mIt.hasNext()) {
        var f = mIt.next();
        if (!mFile || f.getLastUpdated().getTime() > mFile.getLastUpdated().getTime()) mFile = f;
      }
      if (!mFile) return jsonOut_({ ok: false, error: "mobile_index.html not found in MahaERP_Cloud_Sync" });
      return jsonOut_({ ok: true, name: mFile.getName(), version: String(mFile.getLastUpdated().getTime()), updatedAt: mFile.getLastUpdated().toISOString(), size: mFile.getSize() });
    }
    if (action === "mobile_html") {
      var mIt2 = folder.getFilesByName("mobile_index.html");
      var mFile2 = null;
      while (mIt2.hasNext()) {
        var f2 = mIt2.next();
        if (!mFile2 || f2.getLastUpdated().getTime() > mFile2.getLastUpdated().getTime()) mFile2 = f2;
      }
      if (!mFile2) return ContentService.createTextOutput("NOT_FOUND").setMimeType(ContentService.MimeType.TEXT);
      return ContentService.createTextOutput(mFile2.getBlob().getDataAsString("UTF-8")).setMimeType(ContentService.MimeType.TEXT);
    }

    // 3) Default ERP Data Sync Read
    var path = String(p.path || "MAHA_CLEAN_live").replace(/[^A-Za-z0-9_\-]/g, "_") + ".json";
    var data = readJson_(folder, path);
    return jsonOut_({ ok: true, data: data });
  } catch (err) {
    return jsonOut_({ error: String(err) });
  }
}

function doPost(e) {
  var lock = LockService.getScriptLock();
  try {
    lock.waitLock(15000);
    var body = JSON.parse((e && e.postData && e.postData.contents) || "{}");
    if (SECRET_TOKEN && body.token !== SECRET_TOKEN) return jsonOut_({ error: "Invalid Token" });
    var folder = getFolder_();
    var safePath = String(body.path || "MAHA_CLEAN_live").replace(/[^A-Za-z0-9_\-]/g, "_");
    var txt = JSON.stringify(body.payload || {});
    writeJson_(folder, safePath + ".json", txt);
    if (body.backupDate && safePath !== "companies_registry") {
      var latestRoot = getOrCreateSubFolder_(folder, "Latest_Backups");
      var rawComp = String(body.companyName || safePath.replace(/_live$/, "")).trim();
      var compFolderName = rawComp.replace(/[^A-Za-z0-9_\- ]/g, "").replace(/\s+/g, "_") || safePath.replace(/_live$/, "");
      var compFolder = getOrCreateSubFolder_(latestRoot, compFolderName);
      var bName = compFolderName + "_Backup_" + String(body.backupDate).replace(/[^0-9\-]/g, "") + ".json";
      writeJson_(compFolder, bName, txt);
      cleanupOldBackups_(compFolder);
    }
    return jsonOut_({ ok: true, saved: safePath });
  } catch (err) {
    return jsonOut_({ error: String(err) });
  } finally {
    try { lock.releaseLock(); } catch (_) {}
  }
}


function getOrCreateSubFolder_(parentFolder, name) {
  var it = parentFolder.getFoldersByName(name);
  if (it.hasNext()) return it.next();
  return parentFolder.createFolder(name);
}
