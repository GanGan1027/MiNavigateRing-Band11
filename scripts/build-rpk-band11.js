"use strict";

// 手环 11 NFC（212x520）RPK 构建脚本。
//
// 用法（从仓库根目录）：
//   node scripts/build-rpk-band11.js
//
// 与 scripts/build-rpk.js 的区别：
//   1. 原脚本调用 aiot 后要求退出码 0。aiot-toolkit 2.0.5 在 Windows 上会在
//      "Migrate temporary project" 阶段用 rimraf 删除 .temp_band-app，某些环境
//      下该删除被拦截（回收站不可用），导致 aiot 以非 0 退出，但 RPK 其实已经
//      生成在 .temp_band-app/dist/ 下。
//   2. 本脚本以"产物是否真实存在"为准，而不是以退出码为准：先从临时目录取回
//      RPK，再清理临时目录。签名证书仍然使用 app/signing 下的 pem，不生成新钥匙。
//   3. 取回后做完整校验：ZIP 内 manifest 的 versionName/versionCode/designWidth、
//      logo.png 尺寸、以及包名。

const fs = require("fs");
const path = require("path");
const crypto = require("crypto");
const { spawnSync } = require("child_process");

const repoRoot = path.resolve(__dirname, "..");
const bandApp = path.join(repoRoot, "band-app");
const tempDir = path.join(repoRoot, ".temp_band-app");
const distDir = path.join(bandApp, "dist");
const signingDir = path.join(repoRoot, "app", "signing");
const privSrc = path.join(signingDir, "private.pem");
const certSrc = path.join(signingDir, "certificate.pem");
const privDest = path.join(bandApp, "sign", "debug", "private.pem");
const certDest = path.join(bandApp, "sign", "debug", "certificate.pem");
const manSrc = path.join(bandApp, "src", "manifest.json");
const toolkitBin = path.join(bandApp, "node_modules", "aiot-toolkit", "lib", "bin.js");

const EXPECTED_DESIGN_WIDTH = 212;
const EXPECTED_LOGO_SIZE = 192;

function die(msg) {
  console.error("[build-rpk-band11] " + msg);
  process.exit(1);
}
function sha256(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}
function rmrf(target) {
  try {
    fs.rmSync(target, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 });
  } catch (err) {
    // 临时目录可能仍被占用，不影响产物判定
  }
}

// 1. 签名材料必须已存在，绝不生成新钥匙
if (!fs.existsSync(privSrc) || !fs.existsSync(certSrc)) {
  die("缺少 app/signing/private.pem 或 certificate.pem；不生成新钥匙。");
}

// 2. 读取源 manifest，版本身份以它为准
if (!fs.existsSync(manSrc)) die("缺少 band-app/src/manifest.json");
let manifest;
try {
  manifest = JSON.parse(fs.readFileSync(manSrc, "utf8"));
} catch (err) {
  die("manifest.json 不是合法 JSON: " + err.message);
}
const { versionName, versionCode, package: pkgName } = manifest;
if (typeof versionName !== "string" || !versionName) die("versionName 非法");
if (!Number.isInteger(versionCode) || versionCode <= 0) die("versionCode 非法");

const expectedRpkName = pkgName + ".debug." + versionName + ".rpk";

// 3. 放置证书，供 aiot 使用
fs.mkdirSync(path.dirname(privDest), { recursive: true });
fs.copyFileSync(privSrc, privDest);
fs.copyFileSync(certSrc, certDest);

// 4. 清理上一次的临时目录与产物
rmrf(tempDir);
rmrf(distDir);
fs.mkdirSync(distDir, { recursive: true });

// 5. 构建。不使用 shell，不传 --check，退出码仅供参考
const build = spawnSync(process.execPath, [toolkitBin, "build"], {
  cwd: bandApp,
  shell: false,
  encoding: "utf8",
  timeout: 300000
});
const buildOut = (build.stdout || "") + (build.stderr || "");

// 6. 取回产物：优先临时目录（aiot 生成地），其次 dist
const candidates = [
  path.join(tempDir, "dist", expectedRpkName),
  path.join(distDir, expectedRpkName)
];
let rpkPath = candidates.find((p) => fs.existsSync(p));
if (!rpkPath) {
  // 兜底：dist 下唯一的包名匹配项
  const found = [];
  for (const dir of [path.join(tempDir, "dist"), distDir]) {
    if (!fs.existsSync(dir) || !fs.statSync(dir).isDirectory()) continue;
    for (const f of fs.readdirSync(dir)) {
      if (f.endsWith(".rpk") && f.startsWith(pkgName)) found.push(path.join(dir, f));
    }
  }
  rpkPath = found[0];
}
if (!rpkPath || !fs.existsSync(rpkPath)) {
  console.error(buildOut.split("\n").filter((l) => l.trim() && !l.includes("    at ")).slice(-15).join("\n"));
  die("未找到 RPK 产物 " + expectedRpkName);
}

// 7. 复制到 dist 并清理临时目录
const finalPath = path.join(distDir, expectedRpkName);
if (path.resolve(rpkPath) !== path.resolve(finalPath)) {
  fs.copyFileSync(rpkPath, finalPath);
}
rmrf(tempDir);

// 8. 校验产物
const bytes = fs.readFileSync(finalPath);
let AdmZip;
try {
  AdmZip = require(path.join(bandApp, "node_modules", "adm-zip"));
} catch (err) {
  die("无法加载 adm-zip: " + err.message);
}
let zip;
try {
  zip = new AdmZip(finalPath);
} catch (err) {
  die("RPK 不是合法 zip: " + err.message);
}
const manEntry = zip.getEntry("manifest.json");
if (!manEntry) die("包内缺少 manifest.json");
let packaged;
try {
  packaged = JSON.parse(manEntry.getData().toString("utf8"));
} catch (err) {
  die("包内 manifest.json 解析失败: " + err.message);
}
if (packaged.versionName !== versionName || packaged.versionCode !== versionCode) {
  die(`包内版本 ${packaged.versionName}/${packaged.versionCode} 与源码 ${versionName}/${versionCode} 不一致`);
}
const dw = packaged.config && packaged.config.designWidth;
if (dw !== EXPECTED_DESIGN_WIDTH) {
  die(`designWidth=${dw}，手环 11 应为 ${EXPECTED_DESIGN_WIDTH}`);
}
if (packaged.package !== pkgName) die(`包名 ${packaged.package} != ${pkgName}`);

const logoEntry = zip.getEntry("logo.png");
if (!logoEntry) die("包内缺少 logo.png");
const logo = logoEntry.getData();
const PNG_SIG = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
const okSig = logo.length >= 24 && logo.slice(0, 8).equals(PNG_SIG);
const lw = okSig ? logo.readUInt32BE(16) : null;
const lh = okSig ? logo.readUInt32BE(20) : null;
if (lw !== EXPECTED_LOGO_SIZE || lh !== EXPECTED_LOGO_SIZE) {
  die(`logo.png 为 ${lw}x${lh}，应为 ${EXPECTED_LOGO_SIZE}x${EXPECTED_LOGO_SIZE}`);
}

// 9. 统计图标数量
const iconCount = zip.getEntries().filter(
  (e) => e.entryName.startsWith("common/images/") && e.entryName.endsWith(".png")
).length;

const digest = sha256(bytes);
const record = {
  result: "success",
  rpkPath: path.relative(repoRoot, finalPath),
  bytes: bytes.length,
  sha256: digest,
  versionName,
  versionCode,
  package: pkgName,
  designWidth: dw,
  logoSize: `${lw}x${lh}`,
  navIcons: iconCount,
  device: "Xiaomi Smart Band 11 NFC (212x520)"
};
fs.writeFileSync(
  path.join(distDir, "rpk-build-record.json"),
  JSON.stringify(record, null, 2) + "\n"
);

console.log(JSON.stringify(record, null, 2));
console.log("[build-rpk-band11] rpk " + finalPath);
console.log("[build-rpk-band11] bytes " + bytes.length);
console.log("[build-rpk-band11] sha256 " + digest);
