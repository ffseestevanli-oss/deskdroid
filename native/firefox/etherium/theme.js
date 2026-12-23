
// ---- DD Party: DeskDroid's look for the browser (chrome/*.css) -------------
// AutoConfig runs this at startup with the browser's privileges (settings.sh
// turns its sandbox off), so the style sheets apply in every profile,
// including a new one, without userChrome.css in it.
try {
  const sss = Cc["@mozilla.org/content/style-sheet-service;1"].getService(Ci.nsIStyleSheetService);
  for (const name of ["userChrome.css", "userContent.css"]) {
    const f = Services.dirsvc.get("GreD", Ci.nsIFile);
    f.append("etherium-chrome");
    f.append(name);
    if (!f.exists()) continue;
    const uri = Services.io.newFileURI(f);
    if (!sss.sheetRegistered(uri, sss.USER_SHEET)) sss.loadAndRegisterSheet(uri, sss.USER_SHEET);
  }
} catch (e) {
  Cu.reportError("Etherium: DD Party style sheets: " + e);
}

// ---- DD Party: the browser theme (theme/, as Steven's desktop Firefox has) --
// Installed as a built-in add-on from the browser's own folder, as Firefox
// installs its own themes, so it needs no signature. It is switched on once,
// on the first start that has it; after that it's the user's choice
// (Add-ons and themes › Themes).
try {
  const dir = Services.dirsvc.get("GreD", Ci.nsIFile);
  dir.append("etherium-theme");
  if (dir.exists()) {
    Services.io.getProtocolHandler("resource").QueryInterface(Ci.nsIResProtocolHandler)
      .setSubstitution("etherium-theme", Services.io.newFileURI(dir));
    const ID = "dd-party-theme@deskdroid.io";
    const { AddonManager } = ChromeUtils.importESModule("resource://gre/modules/AddonManager.sys.mjs");
    // After the first window is up: the add-on database is loaded by then,
    // so the switch sticks (at final-ui-startup it was lost).
    Services.obs.addObserver(function installTheme() {
      Services.obs.removeObserver(installTheme, "browser-delayed-startup-finished");
      (async () => {
        const manifest = dir.clone();
        manifest.append("manifest.json");
        const { NetUtil } = ChromeUtils.importESModule("resource://gre/modules/NetUtil.sys.mjs");
        const stream = NetUtil.newChannel({ uri: Services.io.newFileURI(manifest), loadUsingSystemPrincipal: true }).open();
        const { version } = JSON.parse(NetUtil.readInputStreamToString(stream, stream.available(), { charset: "UTF-8" }));
        stream.close();
        await AddonManager.maybeInstallBuiltinAddon(ID, version, "resource://etherium-theme/");
        if (!Services.prefs.getBoolPref("etherium.ddparty.themeApplied", false)) {
          const theme = await AddonManager.getAddonByID(ID);
          if (theme) await theme.enable();
          Services.prefs.setBoolPref("etherium.ddparty.themeApplied", true);
        }
      })().catch(e => Cu.reportError("Etherium: DD Party theme: " + e));
    }, "browser-delayed-startup-finished");
  }
} catch (e) {
  Cu.reportError("Etherium: DD Party theme: " + e);
}
