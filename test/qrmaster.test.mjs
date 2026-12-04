import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const rootDir = resolve(dirname(fileURLToPath(import.meta.url)), "..");

function readRepoText(relPath) {
  return readFileSync(resolve(rootDir, relPath), "utf8");
}

function sha256Of(relPath) {
  return createHash("sha256")
    .update(readFileSync(resolve(rootDir, relPath)))
    .digest("hex");
}

test("UI uses GitBuild glass & gold colors (#E9BE5A -> #C9962E, dark #0D1117) and zero blue", () => {
  const html = readRepoText("index.html");
  const stylesXml = readRepoText("app/src/main/res/values/styles.xml");
  const colorsXml = readRepoText("app/src/main/res/values/colors.xml");
  const mainKt = readRepoText("app/src/main/java/com/youssef/qrmaster/MainActivity.kt");

  assert.ok(html.includes("#E9BE5A"), "missing light gold #E9BE5A");
  assert.ok(html.includes("#C9962E"), "missing deep gold #C9962E");
  assert.ok(html.includes("#0D1117"), "missing dark mode background #0D1117");
  assert.ok(html.includes("linear-gradient(160deg, #E9BE5A, #C9962E)"), "missing primary gold gradient");
  assert.ok(html.includes("-webkit-tap-highlight-color: transparent !important"), "tap highlight must be transparent");

  for (const [label, source] of [
    ["index.html", html],
    ["styles.xml", stylesXml],
    ["colors.xml", colorsXml],
    ["MainActivity.kt", mainKt]
  ]) {
    const hexes = source.match(/#[0-9a-fA-F]{6}\b/g) || [];
    for (const hex of hexes) {
      if (hex.toUpperCase() === "#0D1117") continue;
      const r = Number.parseInt(hex.slice(1, 3), 16);
      const g = Number.parseInt(hex.slice(3, 5), 16);
      const b = Number.parseInt(hex.slice(5, 7), 16);
      assert.ok(
        !(b > r + 20 && b > g + 15),
        `unexpected blue hex color ${hex} in ${label}`
      );
    }
  }
});

test("All four screens, top bar, floating pill tabbar, and GitBuild click sound exist", () => {
  const html = readRepoText("index.html");
  assert.match(html, /class="topbar"/);
  assert.match(html, /class="tabbar"/);
  for (const pageId of ["page-home", "page-generate", "page-history", "page-settings"]) {
    assert.ok(html.includes(`id="${pageId}"`), `missing screen ${pageId}`);
  }
  assert.ok(html.includes("center: 1520, q: 0.7, hp: 700"), "missing GitBuild primary click voice");
  assert.ok(html.includes("center: 2280, q: 1.1, hp: 1200"), "missing GitBuild tab click voice");
  assert.ok(html.includes("center: 1880, q: 1.1, hp: 1200"), "missing GitBuild tap click voice");
});

test("App icon is preserved byte-for-byte across web, assets, and Android mipmap without cropping", () => {
  const rootIconHash = sha256Of("icon.jpg");
  const assetIconHash = sha256Of("app/src/main/assets/icon.jpg");
  const mipmapIconHash = sha256Of("app/src/main/res/mipmap-nodpi/ic_launcher.jpg");

  assert.equal(assetIconHash, rootIconHash);
  assert.equal(mipmapIconHash, rootIconHash);
  assert.ok(!existsSync(resolve(rootDir, "app/src/main/res/mipmap-anydpi-v26")), "adaptive icon mask must not crop icon");
});

test("No AI messages, AI assistant, or AI chat exist anywhere in the app", () => {
  const html = readRepoText("index.html");
  const mainKt = readRepoText("app/src/main/java/com/youssef/qrmaster/MainActivity.kt");
  const otaKt = readRepoText("app/src/main/java/com/youssef/qrmaster/OtaUpdateManager.kt");

  const forbidden = [/ذكاء\s*اصطناعي/i, /مساعد\s*ذكي/i, /\bChatGPT\b/i, /\bAI\b/];
  for (const pattern of forbidden) {
    assert.doesNotMatch(html, pattern);
    assert.doesNotMatch(mainKt, pattern);
    assert.doesNotMatch(otaKt, pattern);
  }
});

test("OTA bundle script generates verified ota-bundle.zip, ota-manifest.json, and synced assets", () => {
  execFileSync("node", ["scripts/build-ota-bundle.mjs"], {
    cwd: rootDir,
    env: { ...process.env, GITHUB_RUN_NUMBER: "7" },
    stdio: "pipe"
  });

  const manifest = JSON.parse(readRepoText("build/ota/ota-manifest.json"));
  assert.equal(manifest.bundleVersion, 107);
  assert.equal(manifest.versionName, "2.0.7");
  assert.equal(manifest.minNativeVersion, 1);
  assert.match(manifest.bundleSha256, /^[0-9a-f]{64}$/);

  const actualZipSha = sha256Of("build/ota/ota-bundle.zip");
  assert.equal(actualZipSha, manifest.bundleSha256);

  const zipListing = execFileSync("unzip", ["-l", resolve(rootDir, "build/ota/ota-bundle.zip")], {
    encoding: "utf8"
  });
  for (const requiredEntry of ["index.html", "icon.jpg", "ota-builtin.json", "vendor/qr.min.js"]) {
    assert.ok(zipListing.includes(requiredEntry), `missing ${requiredEntry} in ota-bundle.zip`);
  }

  // Restore baseline local version 2.0.0 (bundle 100)
  execFileSync("node", ["scripts/build-ota-bundle.mjs"], {
    cwd: rootDir,
    env: { ...process.env, GITHUB_RUN_NUMBER: "0" },
    stdio: "pipe"
  });

  assert.equal(readRepoText("index.html"), readRepoText("app/src/main/assets/index.html"));
});
