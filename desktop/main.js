// Matrix Messenger for Windows and Mac: the web app in its own window,
// with camera/mic for calls and files saved straight to Downloads.
const { app, BrowserWindow, shell, session, protocol, net, systemPreferences, Menu } = require("electron");
const path = require("path");
const { pathToFileURL } = require("url");

const API = "https://matrix-server-69u5.onrender.com";
const WEB_DIR = path.join(__dirname, "app");

// Serve the web app from app://matrix/ so it runs as a secure page (needed for calls and passwords).
protocol.registerSchemesAsPrivileged([
  { scheme: "app", privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true } },
]);

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  let win = null;

  app.on("second-instance", () => {
    if (win) {
      if (win.isMinimized()) win.restore();
      win.focus();
    }
  });

  function createWindow() {
    win = new BrowserWindow({
      width: 1200,
      height: 800,
      minWidth: 380,
      minHeight: 500,
      title: "Matrix Messenger",
      backgroundColor: "#ffffff",
      icon: path.join(__dirname, "build", "icon.png"),
      autoHideMenuBar: true,
      webPreferences: { contextIsolation: true, sandbox: true },
    });

    win.loadURL("app://matrix/index.html");

    // Links open in the normal browser; files from the server download straight away.
    win.webContents.setWindowOpenHandler(({ url }) => {
      if (url.startsWith(API + "/files/")) win.webContents.downloadURL(url);
      else if (/^https?:\/\//.test(url)) shell.openExternal(url);
      return { action: "deny" };
    });
    win.webContents.on("will-navigate", (e, url) => {
      if (!url.startsWith("app://")) {
        e.preventDefault();
        shell.openExternal(url);
      }
    });
    win.on("closed", () => { win = null; });
  }

  // Windows needs this for notifications to show.
  if (process.platform === "win32") app.setAppUserModelId("com.moonlight.matrixmessenger.desktop");

  app.whenReady().then(() => {
    protocol.handle("app", (request) => {
      const { pathname } = new URL(request.url);
      const file = path.normalize(path.join(WEB_DIR, decodeURIComponent(pathname)));
      if (!file.startsWith(WEB_DIR)) return new Response("Not found", { status: 404 });
      return net.fetch(pathToFileURL(file).toString());
    });

    // Camera and microphone for calls, and notifications. On a Mac, macOS asks first.
    session.defaultSession.setPermissionRequestHandler(async (_wc, permission, callback, details) => {
      if (permission === "notifications") return callback(true);
      if (permission !== "media") return callback(false);
      if (process.platform === "darwin") {
        const types = details.mediaTypes || [];
        try {
          if (types.includes("audio")) await systemPreferences.askForMediaAccess("microphone");
          if (types.includes("video")) await systemPreferences.askForMediaAccess("camera");
        } catch (e) { /* asked already */ }
      }
      callback(true);
    });
    session.defaultSession.setPermissionCheckHandler((_wc, permission) => permission === "media" || permission === "notifications");

    if (process.platform === "darwin") {
      // Mac apps need an Edit menu for copy and paste to work.
      Menu.setApplicationMenu(Menu.buildFromTemplate([
        { role: "appMenu" }, { role: "editMenu" }, { role: "viewMenu" }, { role: "windowMenu" },
      ]));
    } else {
      Menu.setApplicationMenu(null);
    }

    createWindow();
    app.on("activate", () => { if (BrowserWindow.getAllWindows().length === 0) createWindow(); });
  });

  app.on("window-all-closed", () => {
    if (process.platform !== "darwin") app.quit();
  });
}
