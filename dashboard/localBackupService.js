const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');

let Bonjour = null;
try {
  ({ Bonjour } = require('bonjour-service'));
} catch (_err) {
  // mDNS is optional at runtime; manual PC address entry remains available.
}

const BACKUP_ROOT = path.resolve(
  process.env.LOCAL_BACKUP_DIR || path.join(os.homedir(), 'Pictures', 'AI Smart Schedule Backups')
);
const INCOMING_ROOT = path.join(BACKUP_ROOT, '.incoming');
const MANIFEST_PATH = path.join(BACKUP_ROOT, '.manifest.json');
const TOKEN_PATH = path.join(__dirname, '.local-backup-token');
const MAX_TOTAL_CHUNKS = 200_000;
const MAX_CHUNK_BYTES = 2 * 1024 * 1024 + 64 * 1024;

let mdns = null;

function isLocalOnly() {
  return String(process.env.LOCAL_BACKUP_ONLY || '').toLowerCase() === 'true';
}

function ensureDirectories() {
  fs.mkdirSync(BACKUP_ROOT, { recursive: true });
  fs.mkdirSync(INCOMING_ROOT, { recursive: true });
}

function readToken() {
  ensureDirectories();
  const fromEnv = String(process.env.LOCAL_BACKUP_TOKEN || '').trim();
  if (fromEnv) return fromEnv;

  if (fs.existsSync(TOKEN_PATH)) {
    const existing = fs.readFileSync(TOKEN_PATH, 'utf8').trim();
    if (existing) return existing;
  }

  const token = crypto.randomBytes(32).toString('base64url');
  fs.writeFileSync(TOKEN_PATH, `${token}\n`, { encoding: 'utf8', mode: 0o600 });
  return token;
}

function tokenMatches(candidate) {
  const expected = Buffer.from(readToken());
  const actual = Buffer.from(String(candidate || '').trim());
  return expected.length === actual.length && crypto.timingSafeEqual(expected, actual);
}

function readManifest() {
  ensureDirectories();
  if (!fs.existsSync(MANIFEST_PATH)) return { files: {} };
  try {
    const data = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));
    return data && data.files && typeof data.files === 'object' ? data : { files: {} };
  } catch (_err) {
    return { files: {} };
  }
}

function writeManifest(manifest) {
  const tempPath = `${MANIFEST_PATH}.tmp`;
  fs.writeFileSync(tempPath, JSON.stringify(manifest, null, 2), 'utf8');
  fs.renameSync(tempPath, MANIFEST_PATH);
}

function safeFilename(input) {
  const replaced = String(input || 'media').replace(/[\\/]/g, '_');
  const base = path.basename(replaced);
  const safe = base
    .replace(/[^\w.\-가-힣 ]/g, '_')
    .replace(/^\.+$/, '_')
    .trim()
    .slice(0, 160);
  return safe || 'media';
}

function isWithinRoot(candidate, root) {
  const relative = path.relative(path.resolve(root), path.resolve(candidate));
  return relative !== '..' && !relative.startsWith(`..${path.sep}`) && !path.isAbsolute(relative);
}

function categoryForMime(mimeType, filename) {
  if (String(mimeType || '').toLowerCase().startsWith('video/')) return 'videos';
  if (String(mimeType || '').toLowerCase().startsWith('image/')) return 'photos';
  const extension = path.extname(filename).toLowerCase();
  return ['.mp4', '.mov', '.avi', '.mkv', '.webm', '.3gp', '.m4v'].includes(extension)
    ? 'videos'
    : 'photos';
}

function validId(value, pattern) {
  return typeof value === 'string' && pattern.test(value);
}

function removeFile(filePath) {
  if (filePath && fs.existsSync(filePath)) fs.rmSync(filePath, { force: true });
}

function cleanupUpload(uploadDir) {
  if (uploadDir && isWithinRoot(uploadDir, INCOMING_ROOT)) {
    fs.rmSync(uploadDir, { recursive: true, force: true });
  }
}

function getInfo() {
  return {
    success: true,
    deviceName: process.env.BACKUP_PC_NAME || os.hostname(),
    localOnly: isLocalOnly(),
    storagePath: BACKUP_ROOT
  };
}

function storeChunk({ file, uploadId, chunkIndex, totalChunks, filename, mediaId, mimeType, size, dateModified }) {
  if (!file?.path) throw new Error('업로드 임시 파일이 없습니다.');
  if (!validId(mediaId, /^[a-f0-9]{32,128}$/i)) throw new Error('mediaId가 올바르지 않습니다.');
  if (!validId(uploadId, /^[a-z0-9-]{8,80}$/i)) throw new Error('uploadId가 올바르지 않습니다.');

  const index = Number.parseInt(chunkIndex, 10);
  const total = Number.parseInt(totalChunks, 10);
  if (!Number.isInteger(index) || !Number.isInteger(total) || index < 0 || index >= total || total < 1 || total > MAX_TOTAL_CHUNKS) {
    throw new Error('청크 메타데이터가 올바르지 않습니다.');
  }
  if (file.size > MAX_CHUNK_BYTES) throw new Error('청크 크기가 너무 큽니다.');

  const manifest = readManifest();
  if (manifest.files[mediaId]) {
    removeFile(file.path);
    return { success: true, complete: true, duplicate: true, message: '이미 백업된 파일입니다.' };
  }

  const uploadDir = path.join(INCOMING_ROOT, mediaId, uploadId);
  fs.mkdirSync(uploadDir, { recursive: true });
  const chunkPath = path.join(uploadDir, `chunk_${index}`);
  if (!isWithinRoot(chunkPath, INCOMING_ROOT)) throw new Error('안전하지 않은 저장 경로입니다.');
  fs.renameSync(file.path, chunkPath);

  if (index !== total - 1) {
    return { success: true, complete: false, message: `청크 ${index + 1}/${total} 수신` };
  }

  const partPath = path.join(INCOMING_ROOT, `${mediaId}.part`);
  let fd = null;
  try {
    fd = fs.openSync(partPath, 'w');
    for (let current = 0; current < total; current += 1) {
      const currentPath = path.join(uploadDir, `chunk_${current}`);
      if (!fs.existsSync(currentPath)) throw new Error(`청크 ${current}가 없습니다.`);
      const buffer = fs.readFileSync(currentPath);
      fs.writeSync(fd, buffer);
    }
  } catch (err) {
    removeFile(partPath);
    cleanupUpload(uploadDir);
    throw err;
  } finally {
    if (fd !== null) fs.closeSync(fd);
  }

  const category = categoryForMime(mimeType, filename);
  const targetDir = path.join(BACKUP_ROOT, category);
  const targetName = `${mediaId.slice(0, 12)}_${safeFilename(filename)}`;
  const targetPath = path.join(targetDir, targetName);
  if (!isWithinRoot(targetPath, BACKUP_ROOT)) {
    removeFile(partPath);
    cleanupUpload(uploadDir);
    throw new Error('안전하지 않은 최종 저장 경로입니다.');
  }

  fs.mkdirSync(targetDir, { recursive: true });
  fs.renameSync(partPath, targetPath);
  const stat = fs.statSync(targetPath);
  const declaredSize = Number.parseInt(size, 10) || 0;
  if (declaredSize > 0 && declaredSize !== stat.size) {
    removeFile(targetPath);
    cleanupUpload(uploadDir);
    throw new Error(`파일 크기가 일치하지 않습니다. expected=${declaredSize} actual=${stat.size}`);
  }

  manifest.files[mediaId] = {
    filename: targetName,
    category,
    path: targetPath,
    size: stat.size,
    mimeType: String(mimeType || 'application/octet-stream'),
    dateModified: Number.parseInt(dateModified, 10) || 0,
    receivedAt: new Date().toISOString()
  };
  writeManifest(manifest);
  cleanupUpload(uploadDir);

  return { success: true, complete: true, message: '파일이 PC에 저장되었습니다.' };
}

function startMdns(port) {
  if (!isLocalOnly() || !Bonjour) {
    if (isLocalOnly()) console.warn('[LOCAL-BACKUP] bonjour-service가 없어 mDNS 자동 발견을 건너뜁니다.');
    return;
  }
  const name = process.env.BACKUP_PC_NAME || os.hostname();
  try {
    mdns = new Bonjour();
    mdns.publish({
      name,
      type: 'aischedule-backup',
      protocol: 'tcp',
      port,
      txt: { version: '1', path: '/api/local-backup' }
    });
    console.log(`[LOCAL-BACKUP] mDNS advertised as ${name} (_aischedule-backup._tcp)`);
  } catch (err) {
    console.warn('[LOCAL-BACKUP] mDNS advertisement failed:', err.message);
  }
}

function stopMdns() {
  try {
    mdns?.destroy();
  } catch (_err) {
  }
  mdns = null;
}

module.exports = {
  BACKUP_ROOT,
  INCOMING_ROOT,
  MAX_CHUNK_BYTES,
  ensureDirectories,
  getInfo,
  isLocalOnly,
  readToken,
  tokenMatches,
  storeChunk,
  startMdns,
  stopMdns
};
