import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import { copyFileSync, existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const rootDir = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const runNumber = Number.parseInt(process.env.GITHUB_RUN_NUMBER || "0", 10) || 0;
const bundleVersion = Number.parseInt(
  process.env.QRMASTER_BUNDLE_VERSION || String(100 + runNumber),
  10
);
const versionName = process.env.QRMASTER_VERSION_NAME || (runNumber > 0 ? `2.0.${runNumber}` : "2.0.0");
const nativeVersion = Number.parseInt(process.env.QRMASTER_MIN_NATIVE_VERSION || "1", 10);
const repoSlug = process.env.GITHUB_REPOSITORY || "f0uri/qrmaster";
const apkPathArg = process.env.QRMASTER_APK_PATH || "";

function sha256File(filePath) {
  const bytes = readFileSync(filePath);
  return createHash("sha256").update(bytes).digest("hex");
}

const builtinMeta = {
  bundleVersion,
  versionName,
  nativeVersion
};

const builtinJson = JSON.stringify(builtinMeta, null, 2) + "\n";
writeFileSync(resolve(rootDir, "ota-builtin.json"), builtinJson, "utf8");

const assetsDir = resolve(rootDir, "app/src/main/assets");
mkdirSync(resolve(assetsDir, "vendor"), { recursive: true });
writeFileSync(resolve(assetsDir, "ota-builtin.json"), builtinJson, "utf8");
copyFileSync(resolve(rootDir, "index.html"), resolve(assetsDir, "index.html"));
copyFileSync(resolve(rootDir, "icon.jpg"), resolve(assetsDir, "icon.jpg"));
copyFileSync(resolve(rootDir, "vendor/qr.min.js"), resolve(assetsDir, "vendor/qr.min.js"));

const outDir = resolve(rootDir, "build/ota");
const stageDir = resolve(outDir, "stage");
rmSync(outDir, { recursive: true, force: true });
mkdirSync(resolve(stageDir, "vendor"), { recursive: true });

copyFileSync(resolve(rootDir, "index.html"), resolve(stageDir, "index.html"));
copyFileSync(resolve(rootDir, "icon.jpg"), resolve(stageDir, "icon.jpg"));
copyFileSync(resolve(rootDir, "ota-builtin.json"), resolve(stageDir, "ota-builtin.json"));
copyFileSync(resolve(rootDir, "vendor/qr.min.js"), resolve(stageDir, "vendor/qr.min.js"));

const bundleZipPath = resolve(outDir, "ota-bundle.zip");
execFileSync(
  "zip",
  ["-rq", "-9", bundleZipPath, "index.html", "icon.jpg", "ota-builtin.json", "vendor/qr.min.js"],
  { cwd: stageDir, stdio: "inherit" }
);

const bundleSha256 = sha256File(bundleZipPath);
const releaseBase = `https://github.com/${repoSlug}/releases/latest/download`;

const manifest = {
  bundleVersion,
  versionName,
  minNativeVersion: nativeVersion,
  bundleUrl: `${releaseBase}/ota-bundle.zip`,
  bundleSha256,
  apkUrl: `${releaseBase}/QRMaster.apk`,
  apkSha256: ""
};

if (apkPathArg && existsSync(resolve(rootDir, apkPathArg))) {
  manifest.apkSha256 = sha256File(resolve(rootDir, apkPathArg));
}

const manifestJson = JSON.stringify(manifest, null, 2) + "\n";
writeFileSync(resolve(outDir, "ota-manifest.json"), manifestJson, "utf8");
writeFileSync(resolve(rootDir, "ota-manifest.json"), manifestJson, "utf8");
rmSync(stageDir, { recursive: true, force: true });

console.log(`OTA bundle built: v${versionName} (bundle ${bundleVersion}) sha256=${bundleSha256}`);
