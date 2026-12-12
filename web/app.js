'use strict';

const $ = (id) => document.getElementById(id);
const ipEl = $('ip');
const codeEl = $('code');
const statusEl = $('status');
const statusDotEl = $('statusDot');
const connectButtonEl = $('connectButton');
const disconnectButtonEl = $('disconnectButton');
const screenEl = $('screen');
const placeholderEl = $('placeholder');
const textEl = $('text');
const fileEl = $('file');
const uploadEl = $('upload');
const uploadBarFillEl = $('uploadBarFill');
const fileStatusEl = $('fileStatus');
const downloadBarFillEl = $('downloadBarFill');
const downloadStatusEl = $('downloadStatus');
const downloadLinkEl = $('downloadLink');
const screenshotEl = $('screenshot');
const dataResolutionEl = $('dataResolution');
const dataFramesEl = $('dataFrames');
const dataFpsEl = $('dataFps');
const dataLastFrameEl = $('dataLastFrame');
const keyButtons = { back: $('back'), home: $('home'), recents: $('recents') };
const sendButtonEl = $('send');

const CHUNK_BYTES = 1024 * 1024; // 1 MB per potongan binary
const MAX_FILE_BYTES = 10 * 1024 * 1024 * 1024;
const IP_STORAGE_KEY = 'remotedroid.ip';

let socket = null;
let pairing = false;        // socket terbuka, menunggu pesan paired
let paired = false;         // HP sudah menyetujui koneksi
let intentionalClose = false;
let pairingError = '';
let pendingFile = null;
let uploadBusy = false;
let incomingPhoneFile = null;
let downloadUrl = null;
let lastFrameBlob = null;
let frameUrl = null;
let frameCount = 0;
let frameTimes = [];        // timestamp frame 2 detik terakhir, untuk FPS
let lastFrameAt = 0;
let pairedAt = 0;
let noFrameWarned = false;
let connectedIp = '';

// IP terakhir disimpan agar tidak perlu diketik ulang. Kode tidak pernah disimpan.
try {
  const savedIp = localStorage.getItem(IP_STORAGE_KEY);
  if (savedIp) ipEl.value = savedIp;
} catch { /* localStorage tidak tersedia */ }

function setStatus(text, state) { // state: 'idle' | 'busy' | 'ok' | 'error'
  statusEl.textContent = text;
  statusEl.className = state === 'ok' || state === 'error' ? state : '';
  statusDotEl.className = 'dot' + (state === 'ok' ? ' ok' : state === 'error' ? ' error' : '');
}

// Semua kontrol mengikuti keadaan nyata: hanya aktif setelah paired.
function setControls() {
  const active = paired;
  for (const button of Object.values(keyButtons)) button.disabled = !active;
  sendButtonEl.disabled = !active;
  textEl.disabled = !active;
  fileEl.disabled = !active || uploadBusy;
  uploadEl.disabled = !active || uploadBusy || !pendingFile;
  screenshotEl.disabled = !active || !lastFrameBlob;
  connectButtonEl.disabled = pairing || paired;
  disconnectButtonEl.disabled = !(pairing || paired);
  ipEl.disabled = pairing || paired;
  codeEl.disabled = pairing || paired;
}

function send(obj) {
  if (socket && socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify(obj));
}

function formatMB(bytes) {
  return (bytes / (1024 * 1024)).toFixed(1).replace('.', ',') + ' MB';
}

function setUploadProgress(sentBytes, totalBytes) {
  const pct = totalBytes ? Math.min(100, Math.floor(sentBytes / totalBytes * 100)) : 100;
  uploadBarFillEl.style.width = pct + '%';
  return pct;
}

function resetDataBar() {
  frameCount = 0;
  frameTimes = [];
  lastFrameAt = 0;
  dataResolutionEl.textContent = '—';
  dataFramesEl.textContent = '0';
  dataFpsEl.textContent = '—';
  dataLastFrameEl.textContent = '—';
}

function resetSessionUi() {
  pairing = false;
  paired = false;
  pairedAt = 0;
  noFrameWarned = false;
  incomingPhoneFile = null;
  if (frameUrl) { URL.revokeObjectURL(frameUrl); frameUrl = null; }
  lastFrameBlob = null;
  screenEl.removeAttribute('src');
  screenEl.hidden = true;
  placeholderEl.hidden = false;
  resetDataBar();
  setControls();
}

function connect() {
  const ip = ipEl.value.trim();
  const code = codeEl.value.trim();
  if (!/^\d{1,3}(\.\d{1,3}){3}$/.test(ip)) { setStatus('Alamat IP tidak valid.', 'error'); return; }
  if (!/^\d{6}$/.test(code)) { setStatus('Kode harus 6 digit.', 'error'); return; }
  try { localStorage.setItem(IP_STORAGE_KEY, ip); } catch { /* abaikan */ }

  connectedIp = ip;
  pairing = true;
  pairingError = '';
  intentionalClose = false;
  setStatus('Menghubungkan ke ' + ip + ':8765 — setujui koneksi di HP.', 'busy');
  setControls();
  try {
    socket = new WebSocket('ws://' + ip + ':8765');
  } catch {
    pairing = false;
    setStatus('Gagal membuka koneksi ke ' + ip + ':8765.', 'error');
    setControls();
    return;
  }
  socket.binaryType = 'arraybuffer';
  socket.onopen = () => send({ type: 'pair', code });
  socket.onmessage = onMessage;
  socket.onerror = () => {
    if (pairing) {
      pairingError = 'Browser tidak dapat membuka koneksi ke ' + ip + ':8765. Cek: ' +
        '(1) HP dan laptop di Wi-Fi yang sama, (2) IP benar, ' +
        '(3) izin jaringan Wi-Fi di HP untuk aplikasi RemoteDroid, ' +
        '(4) AP isolation router. Pastikan juga tidak ada VPN.';
    }
  };
  socket.onclose = () => {
    const wasUploading = uploadBusy;
    uploadBusy = false;
    socket = null;
    resetSessionUi();
    if (wasUploading) fileStatusEl.textContent = 'Pengiriman file terputus sebelum selesai.';
    if (intentionalClose) setStatus('Terputus.', 'idle');
    else if (pairingError) setStatus(pairingError, 'error');
    else setStatus('Koneksi terputus. Perbarui kode di HP lalu hubungkan ulang.', 'error');
    intentionalClose = false;
    pairingError = '';
  };
}

function onMessage(event) {
  if (typeof event.data === 'string') {
    let msg;
    try { msg = JSON.parse(event.data); } catch { return; }
    if (msg.type === 'paired') {
      pairing = false;
      paired = true;
      pairedAt = Date.now();
      noFrameWarned = false;
      if (msg.width && msg.height) dataResolutionEl.textContent = msg.width + '×' + msg.height;
      setStatus('Terhubung ke ' + connectedIp + ':8765. Menunggu frame dari HP…', 'ok');
      setControls();
    } else if (msg.type === 'pong') {
      // keepalive, tidak ada tindakan
    } else if (msg.type === 'file_ready') {
      if (pendingFile && uploadBusy) sendFileInChunks(pendingFile);
    } else if (msg.type === 'file_saved') {
      uploadBusy = false;
      pendingFile = null;
      fileEl.value = '';
      setUploadProgress(1, 1);
      fileStatusEl.textContent = 'Tersimpan di HP: ' + msg.path;
      setControls();
    } else if (msg.type === 'file_from_phone') {
      startIncomingFile(msg);
    } else if (msg.type === 'error') {
      const message = msg.message || 'kesalahan tanpa keterangan';
      if (uploadBusy) {
        uploadBusy = false;
        uploadBarFillEl.style.width = '0';
        fileStatusEl.textContent = 'HP: ' + message;
        setControls();
      } else if (pairing) {
        pairingError = 'HP menolak koneksi: ' + message;
        if (socket) socket.close();
      } else {
        setStatus('HP: ' + message, 'error');
      }
    }
    return;
  }
  if (event.data instanceof ArrayBuffer) {
    if (incomingPhoneFile) receiveFileChunk(event.data);
    else receiveFrame(event.data);
  }
}

function receiveFrame(buffer) {
  const blob = new Blob([buffer], { type: 'image/jpeg' });
  if (frameUrl) URL.revokeObjectURL(frameUrl);
  frameUrl = URL.createObjectURL(blob);
  lastFrameBlob = blob;
  screenEl.src = frameUrl;
  if (screenEl.hidden) {
    screenEl.hidden = false;
    placeholderEl.hidden = true;
  }
  const now = Date.now();
  frameCount += 1;
  lastFrameAt = now;
  frameTimes.push(now);
  frameTimes = frameTimes.filter((t) => now - t <= 2000);
  dataFramesEl.textContent = String(frameCount);
  dataLastFrameEl.textContent = new Date(now).toLocaleTimeString('id-ID');
  if (noFrameWarned) {
    noFrameWarned = false;
    setStatus('Terhubung ke ' + connectedIp + ':8765.', 'ok');
  } else if (frameCount === 1) {
    setStatus('Terhubung ke ' + connectedIp + ':8765.', 'ok');
  }
  if (screenshotEl.disabled && paired) screenshotEl.disabled = false;
}

async function sendFileInChunks(file) {
  let sent = 0;
  try {
    while (sent < file.size) {
      if (!uploadBusy || !socket || socket.readyState !== WebSocket.OPEN) return;
      // Tunggu antrean kirim browser surut agar memori tidak membengkak.
      while (socket.bufferedAmount > 4 * CHUNK_BYTES) {
        await new Promise((resolve) => setTimeout(resolve, 50));
        if (!uploadBusy || !socket || socket.readyState !== WebSocket.OPEN) return;
      }
      const chunk = await file.slice(sent, sent + CHUNK_BYTES).arrayBuffer();
      if (!uploadBusy || !socket || socket.readyState !== WebSocket.OPEN) return;
      socket.send(chunk);
      sent += chunk.byteLength;
      const pct = setUploadProgress(sent, file.size);
      fileStatusEl.textContent = 'Mengirim ' + file.name + ': ' + pct + '% (' +
        formatMB(sent) + ' dari ' + formatMB(file.size) + ')';
    }
    fileStatusEl.textContent = 'Semua data terkirim (' + formatMB(file.size) +
      '). Menunggu konfirmasi HP…';
  } catch {
    uploadBusy = false;
    uploadBarFillEl.style.width = '0';
    fileStatusEl.textContent = 'Gagal membaca file.';
    setControls();
  }
}

function startIncomingFile(msg) {
  incomingPhoneFile = {
    name: msg.name || 'file',
    size: msg.size || 0,
    received: 0,
    chunks: [],
  };
  if (downloadUrl) { URL.revokeObjectURL(downloadUrl); downloadUrl = null; }
  downloadLinkEl.hidden = true;
  downloadBarFillEl.style.width = '0';
  downloadStatusEl.textContent = 'Menerima dari HP: ' + incomingPhoneFile.name +
    ' (0% dari ' + formatMB(incomingPhoneFile.size) + ')';
  if (incomingPhoneFile.size === 0) finishIncomingFile();
}

function receiveFileChunk(buffer) {
  const incoming = incomingPhoneFile;
  incoming.chunks.push(buffer);
  incoming.received += buffer.byteLength;
  const pct = incoming.size
    ? Math.min(100, Math.floor(incoming.received / incoming.size * 100))
    : 100;
  downloadBarFillEl.style.width = pct + '%';
  downloadStatusEl.textContent = 'Menerima dari HP: ' + incoming.name + ': ' + pct +
    '% (' + formatMB(incoming.received) + ' dari ' + formatMB(incoming.size) + ')';
  if (incoming.received >= incoming.size) finishIncomingFile();
}

function finishIncomingFile() {
  const incoming = incomingPhoneFile;
  incomingPhoneFile = null;
  const blob = new Blob(incoming.chunks);
  downloadUrl = URL.createObjectURL(blob);
  downloadLinkEl.href = downloadUrl;
  downloadLinkEl.download = incoming.name;
  downloadLinkEl.textContent = 'Unduh ' + incoming.name;
  downloadLinkEl.hidden = false;
  downloadBarFillEl.style.width = '100%';
  downloadStatusEl.textContent = 'Siap diunduh: ' + incoming.name +
    ' (' + formatMB(incoming.size) + ')';
}

document.getElementById('connect').addEventListener('submit', (event) => {
  event.preventDefault();
  if (pairing || paired) return;
  connect();
});
disconnectButtonEl.addEventListener('click', () => {
  intentionalClose = true;
  uploadBusy = false;
  if (socket) socket.close();
  else { resetSessionUi(); setStatus('Terputus.', 'idle'); }
});

// Sentuhan pada layar: ketuk singkat = tap, geser = swipe.
function normalized(event) {
  const rect = screenEl.getBoundingClientRect();
  return {
    x: Math.min(Math.max((event.clientX - rect.left) / rect.width, 0), 1),
    y: Math.min(Math.max((event.clientY - rect.top) / rect.height, 0), 1),
  };
}
let pointerDown = null;
screenEl.addEventListener('pointerdown', (event) => {
  if (!paired) return;
  if (event.button !== 0 && event.pointerType === 'mouse') return;
  event.preventDefault();
  pointerDown = normalized(event);
  screenEl.setPointerCapture(event.pointerId);
});
screenEl.addEventListener('pointerup', (event) => {
  if (!pointerDown || !paired) { pointerDown = null; return; }
  const point = normalized(event);
  const dx = point.x - pointerDown.x;
  const dy = point.y - pointerDown.y;
  if (Math.hypot(dx * screenEl.clientWidth, dy * screenEl.clientHeight) < 12) {
    send({ type: 'tap', x: point.x, y: point.y });
  } else {
    send({ type: 'swipe', x1: pointerDown.x, y1: pointerDown.y, x2: point.x, y2: point.y, duration: 220 });
  }
  pointerDown = null;
});
screenEl.addEventListener('pointercancel', () => { pointerDown = null; });

keyButtons.back.addEventListener('click', () => send({ type: 'key', key: 'back' }));
keyButtons.home.addEventListener('click', () => send({ type: 'key', key: 'home' }));
keyButtons.recents.addEventListener('click', () => send({ type: 'key', key: 'recents' }));

screenshotEl.addEventListener('click', () => {
  if (!lastFrameBlob) return;
  const url = URL.createObjectURL(lastFrameBlob);
  const link = document.createElement('a');
  link.href = url;
  link.download = 'RemoteDroid-' + new Date().toISOString().replace(/[:.]/g, '-') + '.jpg';
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
});

sendButtonEl.addEventListener('click', () => {
  if (textEl.value) {
    send({ type: 'text', text: textEl.value });
    textEl.value = '';
  }
});
textEl.addEventListener('keydown', (event) => {
  if (event.key === 'Enter') {
    event.preventDefault();
    sendButtonEl.click();
  }
});

fileEl.addEventListener('change', () => {
  pendingFile = fileEl.files && fileEl.files[0] ? fileEl.files[0] : null;
  uploadBarFillEl.style.width = '0';
  if (pendingFile && pendingFile.size > MAX_FILE_BYTES) {
    pendingFile = null;
    fileEl.value = '';
    fileStatusEl.textContent = 'File melebihi batas 10 GB.';
  } else if (pendingFile) {
    fileStatusEl.textContent = pendingFile.name + ' (' + formatMB(pendingFile.size) + ') siap dikirim.';
  } else {
    fileStatusEl.textContent = '';
  }
  setControls(); // mengikuti keadaan paired yang sebenarnya, bukan memaksa aktif
});
uploadEl.addEventListener('click', () => {
  if (!pendingFile || !paired || uploadBusy) return;
  if (!socket || socket.readyState !== WebSocket.OPEN) return;
  uploadBusy = true;
  setUploadProgress(0, pendingFile.size);
  fileStatusEl.textContent = 'Menyiapkan ' + pendingFile.name + ' (' + formatMB(pendingFile.size) + ')…';
  setControls();
  send({ type: 'file_start', name: pendingFile.name, size: pendingFile.size });
});

setInterval(() => {
  if (socket && socket.readyState === WebSocket.OPEN) send({ type: 'ping' });
}, 15000);

// FPS dari frame yang benar-benar masuk dalam 2 detik terakhir.
setInterval(() => {
  if (!paired) return;
  const now = Date.now();
  frameTimes = frameTimes.filter((t) => now - t <= 2000);
  dataFpsEl.textContent = frameCount ? (frameTimes.length / 2).toFixed(1).replace('.', ',') : '—';
}, 500);

// Peringatan bila frame berhenti masuk lebih dari 5 detik.
setInterval(() => {
  if (!paired || noFrameWarned) return;
  const reference = lastFrameAt || pairedAt;
  if (reference && Date.now() - reference > 5000) {
    noFrameWarned = true;
    setStatus('Terhubung, tetapi tidak ada frame >5 detik. Cek status "Frame ke-N terkirim" ' +
      'di HP; bila berhenti, hentikan sesi lalu mulai lagi dan izinkan perekaman layar.', 'error');
  }
}, 1000);

window.addEventListener('beforeunload', () => {
  intentionalClose = true;
  if (socket) socket.close();
});

setControls();
