'use strict';

const byId = (id) => document.getElementById(id);
const stage = byId('stage');
const video = byId('display');
const welcome = byId('welcome');
const notice = byId('notice');
const hint = byId('hint');
const code = byId('code');
const pair = byId('pair');
const connect = byId('connect');
const fullscreen = byId('fullscreen');
const state = byId('state');
const streamSize = byId('stream-size');
const streamRatio = byId('stream-ratio');
const streamUpload = byId('stream-upload');
const streamDownload = byId('stream-download');
const streamLatency = byId('stream-latency');
const virtualForm = byId('virtual-display');
const virtualRatio = byId('virtual-ratio');
const virtualSize = byId('virtual-size');
const applyVirtual = byId('apply-virtual');
const virtualStatus = byId('virtual-status');
const rateNumber = new Intl.NumberFormat(document.documentElement.lang, {maximumFractionDigits: 1});
const tokenKey = 'dex-web-session';

let ws;
let heartbeat;
let retryTimer = 0;
let reconnect = true;
let browserToken = '';
try {
  browserToken = localStorage.getItem(tokenKey) || sessionStorage.getItem(tokenKey) || '';
} catch (_) {
  // A browser with storage disabled can reconnect while this page is open.
}
let paired = false;
let starting = false;
let media;
let source;
let objectUrl;
let chunks = [];
let queuedBytes = 0;
let mouseButtons = 0;
let pendingMove;
let moveTimer = 0;
let hasFrame = false;
let trafficSample;
let pingSequence = 0;
let pendingPing;
let virtualDisplay;
let frameCallback;
let lastLatencyAt = -Infinity;
const frameTimings = new Map();
const clockSamples = [];

function renderDisplayMetrics() {
  const width = video.videoWidth;
  const height = video.videoHeight;
  if (!paired || !media || width <= 0 || height <= 0) return;
  streamSize.textContent = `${width} × ${height}`;
  if (width * 10 === height * 16) {
    streamRatio.textContent = '16:10';
    return;
  }
  // These are the standard display modes grouped as 21:9 in the Android panel.
  if (width * 9 === height * 21 || [[2560, 1080], [3440, 1440], [3840, 1600]].some(([w, h]) => width === w && height === h)) {
    streamRatio.textContent = '21:9';
    return;
  }
  let divisor = width;
  let remainder = height;
  while (remainder) [divisor, remainder] = [remainder, divisor % remainder];
  streamRatio.textContent = `${width / divisor}:${height / divisor}`;
}

function rateLabel(bytesPerSecond) {
  if (bytesPerSecond < 1024) return `${Math.round(bytesPerSecond)} B/s`;
  if (bytesPerSecond < 1024 ** 2) return `${rateNumber.format(bytesPerSecond / 1024)} KB/s`;
  return `${rateNumber.format(bytesPerSecond / 1024 ** 2)} MB/s`;
}

function renderTraffic(data) {
  const {atMs, uploadBytes, downloadBytes} = data;
  if (!paired || ![atMs, uploadBytes, downloadBytes].every(Number.isSafeInteger)) return;
  const previous = trafficSample;
  trafficSample = {atMs, uploadBytes, downloadBytes};
  if (!previous || atMs <= previous.atMs || uploadBytes < previous.uploadBytes || downloadBytes < previous.downloadBytes) return;
  const scale = 1000 / (atMs - previous.atMs);
  streamUpload.textContent = rateLabel((uploadBytes - previous.uploadBytes) * scale);
  streamDownload.textContent = rateLabel((downloadBytes - previous.downloadBytes) * scale);
}

function ping() {
  const now = performance.now();
  if (!paired || (pendingPing && now - pendingPing.sentAt < 6000)) {
    send({type: 'ping'});
    return;
  }
  pendingPing = {id: ++pingSequence, sentAt: now};
  send({type: 'ping', pingId: pendingPing.id});
}

function synchronizeClock(data) {
  if (!paired || !pendingPing || data.pingId !== pendingPing.id) return;
  const sentAt = pendingPing.sentAt;
  pendingPing = undefined;
  const receivedAt = performance.now();
  const phoneReceived = data.phoneReceiveUs / 1000;
  const phoneSent = data.phoneSendUs / 1000;
  const transit = receivedAt - sentAt - (phoneSent - phoneReceived);
  if (!Number.isFinite(transit) || phoneSent < phoneReceived || transit < -1) return;
  const offset = ((phoneReceived - sentAt) + (phoneSent - receivedAt)) / 2;
  clockSamples.push({offset, transit, receivedAt});
  if (clockSamples.length > 8) clockSamples.shift();
}

function trackVideoLatency(activeMedia) {
  if (typeof video.requestVideoFrameCallback !== 'function') return;
  function presented(now, metadata) {
    if (media !== activeMedia) return;
    const ticks = Math.round(metadata.mediaTime * 90_000);
    const captureUs = frameTimings.get(ticks);
    frameTimings.delete(ticks);
    if (now - lastLatencyAt >= 250) {
      lastLatencyAt = now;
      let best;
      for (const sample of clockSamples) {
        if (now - sample.receivedAt < 20_000 && (!best || sample.transit < best.transit)) best = sample;
      }
      const latency = best && captureUs >= 0 ? metadata.expectedDisplayTime + best.offset - captureUs / 1000 : NaN;
      streamLatency.textContent = Number.isFinite(latency) && latency >= 0 ? `${Math.round(latency)} ms` : '—';
    }
    frameCallback = video.requestVideoFrameCallback(presented);
  }
  frameCallback = video.requestVideoFrameCallback(presented);
}

function renderVirtualOptions(data) {
  const activeSize = `${data.width}x${data.height}`;
  const proposed = data.changing && virtualSize.value ? virtualSize.value : activeSize;
  const group = data.options.find(item => item.sizes.some(([w, h]) => `${w}x${h}` === proposed));
  virtualDisplay = {...data, activeSize};
  virtualForm.hidden = false;
  virtualRatio.replaceChildren(...data.options.map(item => new Option(item.ratio, item.ratio)));
  if (group) virtualRatio.value = group.ratio;
  fillVirtualSizes(proposed);
  virtualStatus.textContent = data.changing
    ? dexText('Đang đổi độ phân giải…', 'Changing resolution…')
    : data.message;
}

function fillVirtualSizes(preferred) {
  const options = virtualDisplay.options.find(item => item.ratio === virtualRatio.value)?.sizes || [];
  virtualSize.replaceChildren(...options.map(([w, h]) => new Option(`${w} × ${h}`, `${w}x${h}`)));
  if (options.some(([w, h]) => `${w}x${h}` === preferred)) {
    virtualSize.value = preferred;
  } else if (options.length) {
    const height = virtualDisplay.height;
    const nearest = options.reduce((a, b) => Math.abs(b[1] - height) < Math.abs(a[1] - height) ? b : a);
    virtualSize.value = nearest.join('x');
  }
  virtualRatio.disabled = virtualSize.disabled = virtualDisplay.changing;
  updateVirtualApply();
}

function updateVirtualApply() {
  applyVirtual.disabled = !virtualSize.value || virtualDisplay.changing || virtualSize.value === virtualDisplay.activeSize;
}

function show(title, description) {
  welcome.hidden = false;
  notice.textContent = title;
  hint.textContent = description;
  pair.hidden = true;
  code.hidden = true;
}

function send(event) {
  if (ws?.readyState === WebSocket.OPEN) ws.send(JSON.stringify(event));
}

function resetInput() {
  if (paired) send({type: 'release'});
  pendingMove = undefined;
  mouseButtons = 0;
}

function cleanVideo() {
  const previous = objectUrl;
  media = undefined;
  source = undefined;
  objectUrl = undefined;
  hasFrame = false;
  fullscreen.disabled = true;
  streamSize.textContent = streamRatio.textContent = '—';
  streamLatency.textContent = '—';
  if (frameCallback !== undefined) video.cancelVideoFrameCallback(frameCallback);
  frameCallback = undefined;
  frameTimings.clear();
  lastLatencyAt = -Infinity;
  chunks = [];
  queuedBytes = 0;
  video.removeAttribute('src');
  video.load();
  if (previous) URL.revokeObjectURL(previous);
}

function failVideo(message) {
  if (!media && !paired) return;
  cleanVideo();
  show(dexText("Không phát được video", "Could not play the video"), message);
  stopConnecting();
}

function openVideo(codec) {
  cleanVideo();
  const format = `video/mp4; codecs="${codec}"`;
  if (!window.MediaSource?.isTypeSupported(format)) {
    failVideo(dexText("Chrome này không hỗ trợ H.264 qua Media Source Extensions.", "This browser does not support H.264 through Media Source Extensions."));
    return;
  }
  const activeMedia = new MediaSource();
  media = activeMedia;
  objectUrl = URL.createObjectURL(media);
  media.addEventListener('sourceopen', () => {
    if (media !== activeMedia) return;
    try {
      source = media.addSourceBuffer(format);
      source.addEventListener('updateend', append);
      source.addEventListener('error', () => failVideo(dexText("Chrome đã từ chối fragment H.264.", "Chrome rejected an H.264 fragment.")));
      append();
    } catch (error) {
      failVideo(error.message);
    }
  }, {once: true});
  video.src = objectUrl;
  trackVideoLatency(activeMedia);
}

function append() {
  if (!source || source.updating || media?.readyState !== 'open') return;
  try {
    const ranges = video.buffered;
    if (ranges.length > 0) {
      const last = ranges.length - 1;
      const begin = ranges.start(last);
      const end = ranges.end(last);
      if (video.currentTime < begin || end - video.currentTime > 1.2) {
        video.currentTime = Math.max(begin, end - 0.15);
      }
      if (!hasFrame && video.readyState >= HTMLMediaElement.HAVE_CURRENT_DATA) receivedFrame();
      if (video.paused) video.play().catch(() => {});
      if (video.currentTime - ranges.start(0) > 12) {
        source.remove(0, video.currentTime - 5);
        return;
      }
    }
    const chunk = chunks.shift();
    if (chunk) {
      queuedBytes -= chunk.byteLength;
      source.appendBuffer(chunk);
    }
  } catch (error) {
    failVideo(error.message);
  }
}

function frame(data) {
  if (!media) return;
  if (data.byteLength > 20) {
    const header = new DataView(data, 0, 20);
    if (header.getUint32(0) === 0x44585431) {
      const captureUs = Number(header.getBigInt64(4));
      const ticks = Number(header.getBigInt64(12));
      frameTimings.set(ticks, captureUs);
      if (frameTimings.size > 360) frameTimings.delete(frameTimings.keys().next().value);
      data = new Uint8Array(data, 20);
    }
  }
  queuedBytes += data.byteLength;
  if (queuedBytes > 8 * 1024 * 1024 || chunks.length >= 120) {
    failVideo(dexText("Bộ đệm đầy. Kết nối lại hoặc giảm độ phân giải, bitrate, FPS.", "Video buffer is full. Reconnect or lower the resolution, bitrate, or frame rate."));
    return;
  }
  chunks.push(data);
  append();
}

function receivedFrame() {
  if (!media || !paired || video.readyState < HTMLMediaElement.HAVE_CURRENT_DATA) return;
  hasFrame = true;
  welcome.hidden = true;
  fullscreen.disabled = !stage.requestFullscreen;
}

function onText(data) {
  if (data.type.startsWith('file-')) {
    dexFiles.onMessage(data);
    return;
  }
  switch (data.type) {
    case 'pong':
      renderTraffic(data);
      synchronizeClock(data);
      break;
    case 'virtual-display':
      if (paired && Array.isArray(data.options)) renderVirtualOptions(data);
      break;
    case 'starting':
      starting = true;
      show(dexText("Điện thoại đang mở DeX", "The phone is starting DeX"), dexText("Đã kết nối tới máy chủ. Đang đợi video từ điện thoại.", "Connected to the server. Waiting for video from the phone."));
      state.textContent = dexText("Đang khởi tạo", "Starting");
      break;
    case 'capture-failed':
      dexFiles.reset();
      starting = false;
      closeSocket();
      paired = false;
      cleanVideo();
      show(dexText("Phiên DeX đã dừng", "DeX session stopped"), dexText("Xem trạng thái trên điện thoại và bấm Dừng phiên trước khi thử lại.", "Check the status on the phone and select Stop session before retrying."));
      state.textContent = dexText("Lỗi phiên DeX", "DeX session error");
      break;
    case 'pair-required':
      starting = false;
      saveToken('');
      show(dexText("Ghép nối trình duyệt", "Pair this browser"), dexText("Mở DeX Web trên điện thoại để duyệt mã ghép nối.", "Open DeX Web on the phone to approve the pairing code."));
      pair.hidden = false;
      pair.disabled = false;
      state.textContent = dexText("Cần ghép nối", "Pairing required");
      connect.textContent = dexText("Ngắt kết nối", "Disconnect");
      connect.disabled = false;
      break;
    case 'pair-code':
      show(dexText("Xác nhận trên điện thoại", "Confirm on the phone"), dexText("Chọn Cho phép nếu mã trên điện thoại trùng với mã này.", "Select Allow if the code on the phone matches this code."));
      code.hidden = false;
      code.textContent = data.value;
      state.textContent = dexText("Đang chờ phê duyệt", "Waiting for approval");
      break;
    case 'ready':
      starting = false;
      paired = true;
      connect.textContent = dexText("Ngắt kết nối", "Disconnect");
      connect.disabled = false;
      saveToken(data.value);
      dexFiles.connect(data.value, send);
      ping();
      state.textContent = '';
      show(dexText("Đang đợi video", "Waiting for video"), dexText("Điện thoại đang gửi khung hình H.264 đầu tiên.", "The phone is sending the first H.264 frame."));
      break;
    case 'video':
      openVideo(data.value);
      break;
    case 'error':
      show(dexText("Chưa kết nối", "Not connected"), data.value);
      connect.textContent = dexText("Ngắt kết nối", "Disconnect");
      connect.disabled = false;
      break;
  }
}

function saveToken(token) {
  browserToken = token;
  try {
    if (token) localStorage.setItem(tokenKey, token);
    else localStorage.removeItem(tokenKey);
    sessionStorage.removeItem(tokenKey);
  } catch (_) {
    // The in-memory token remains usable without browser storage.
  }
}

function hello() {
  send({type: 'hello', token: browserToken, timedVideo: true});
}

function closeSocket() {
  resetInput();
  connect.disabled = true;
  ws?.close(1000);
}

function stopConnecting() {
  reconnect = false;
  clearTimeout(retryTimer);
  retryTimer = 0;
  if (ws && ws.readyState < WebSocket.CLOSING) closeSocket();
  else {
    connect.textContent = dexText("Kết nối", "Connect");
    connect.disabled = false;
    show(dexText("Đã ngắt kết nối", "Disconnected"), dexText("Chọn Kết nối để mở lại.", "Select Connect to try again."));
  }
}

function openSocket() {
  retryTimer = 0;
  if (ws?.readyState === WebSocket.OPEN || ws?.readyState === WebSocket.CONNECTING) return;
  show(dexText("Đang kết nối với điện thoại", "Connecting to the phone"), dexText("Điện thoại phải đang mở khóa và cùng mạng.", "The phone must be unlocked and on the same network."));
  paired = false;
  starting = false;
  connect.disabled = true;
  const active = new WebSocket(`ws://${location.host}/control`);
  ws = active;
  active.binaryType = 'arraybuffer';
  active.addEventListener('open', () => {
    hello();
    heartbeat = setInterval(() => {
      if (starting) hello();
      else ping();
    }, 2000);
  });
  active.addEventListener('message', (event) => {
    if (ws !== active) return;
    if (typeof event.data === 'string') onText(JSON.parse(event.data));
    else if (paired) frame(event.data);
  });
  active.addEventListener('close', () => {
    if (ws !== active) return;
    clearInterval(heartbeat);
    ws = undefined;
    dexFiles.reset();
    paired = false;
    trafficSample = undefined;
    pendingPing = undefined;
    clockSamples.length = 0;
    virtualDisplay = undefined;
    virtualForm.hidden = true;
    streamUpload.textContent = streamDownload.textContent = '—';
    streamLatency.textContent = '—';
    resetInput();
    cleanVideo();
    connect.textContent = dexText("Kết nối", "Connect");
    connect.disabled = false;
    state.textContent = dexText("Đã ngắt kết nối", "Disconnected");
    if (reconnect && browserToken) {
      show(dexText("Đang chờ phiên DeX Web", "Waiting for a DeX Web session"), dexText("Mở phiên trên điện thoại. Tab này sẽ tự kết nối lại.", "Start a session on the phone. This tab will reconnect automatically."));
      connect.textContent = dexText("Dừng tự kết nối", "Stop reconnecting");
      retryTimer = setTimeout(openSocket, 3000);
    } else if (![dexText("Không phát được video", "Could not play the video"), dexText("Phiên DeX đã dừng", "DeX session stopped")].includes(notice.textContent)) {
      show(dexText("Đã ngắt kết nối", "Disconnected"), dexText("Chọn Kết nối để quay lại phiên đang chạy trên điện thoại.", "Select Connect to return to the session on the phone."));
    }
  });
}

virtualRatio.addEventListener('change', () => {
  if (virtualDisplay) fillVirtualSizes(virtualDisplay.activeSize);
});
virtualSize.addEventListener('change', () => {
  if (virtualDisplay) updateVirtualApply();
});
virtualForm.addEventListener('submit', event => {
  event.preventDefault();
  if (!paired || !virtualDisplay || applyVirtual.disabled) return;
  const [width, height] = virtualSize.value.split('x').map(Number);
  virtualDisplay.changing = true;
  virtualRatio.disabled = virtualSize.disabled = applyVirtual.disabled = true;
  virtualStatus.textContent = dexText('Đang đổi độ phân giải…', 'Changing resolution…');
  resetInput();
  send({type: 'resize-virtual', width, height});
});

function position(event) {
  const bounds = video.getBoundingClientRect();
  if (!video.videoWidth || !video.videoHeight || !bounds.width || !bounds.height) return null;
  const scale = Math.min(bounds.width / video.videoWidth, bounds.height / video.videoHeight);
  const w = video.videoWidth * scale;
  const h = video.videoHeight * scale;
  return {
    x: (event.clientX - bounds.left - (bounds.width - w) / 2) / w,
    y: (event.clientY - bounds.top - (bounds.height - h) / 2) / h,
  };
}

function flushMove() {
  if (moveTimer) cancelAnimationFrame(moveTimer);
  moveTimer = 0;
  if (pendingMove && paired && ws.bufferedAmount < 32768) send(pendingMove);
  pendingMove = undefined;
}

video.addEventListener('mousedown', (event) => {
  if (!hasFrame || !paired || event.button > 2) return;
  event.preventDefault();
  const coordinates = position(event);
  if (!coordinates || coordinates.x < 0 || coordinates.x >= 1 || coordinates.y < 0 || coordinates.y >= 1) return;
  video.focus();
  flushMove();
  mouseButtons |= 1 << event.button;
  send({type: 'down', button: event.button, ...coordinates});
});

window.addEventListener('mouseup', (event) => {
  if (!paired || !(mouseButtons & (1 << event.button))) return;
  event.preventDefault();
  flushMove();
  mouseButtons &= ~(1 << event.button);
  const coordinates = position(event);
  if (coordinates) send({type: 'up', button: event.button, ...coordinates});
  else resetInput();
});

window.addEventListener('mousemove', (event) => {
  if (!hasFrame || !paired || (!mouseButtons && event.target !== video)) return;
  const coordinates = position(event);
  if (!coordinates) return;
  pendingMove = {type: 'move', ...coordinates};
  if (!moveTimer) moveTimer = requestAnimationFrame(flushMove);
});

video.addEventListener('wheel', (event) => {
  if (!hasFrame || !paired) return;
  const coordinates = position(event);
  if (!coordinates) return;
  event.preventDefault();
  const scale = event.deltaMode === 1 ? 1 : event.deltaMode === 2 ? 8 : 1 / 90;
  send({type: 'scroll', ...coordinates, h: -event.deltaX * scale, v: -event.deltaY * scale});
}, {passive: false});

video.addEventListener('contextmenu', (event) => event.preventDefault());
video.addEventListener('auxclick', (event) => event.preventDefault());
video.addEventListener('loadeddata', receivedFrame);
video.addEventListener('loadedmetadata', renderDisplayMetrics);
video.addEventListener('resize', renderDisplayMetrics);
video.addEventListener('playing', receivedFrame);
video.addEventListener('error', () => failVideo(video.error?.message || dexText("Lỗi bộ giải mã video.", "Video decoder error.")));
for (const [name, type] of [['keydown', 'kd'], ['keyup', 'ku']]) {
  video.addEventListener(name, (event) => {
    if (!hasFrame || !paired || !event.code) return;
    event.preventDefault();
    send({type, code: event.code});
  });
}
video.addEventListener('blur', resetInput);
window.addEventListener('blur', resetInput);
window.addEventListener('pagehide', stopConnecting);
document.addEventListener('visibilitychange', () => { if (document.hidden) resetInput(); });
pair.addEventListener('click', () => {
  pair.disabled = true;
  send({type: 'pair'});
});
connect.addEventListener('click', () => {
  if (retryTimer || ws?.readyState === WebSocket.OPEN) {
    stopConnecting();
  } else {
    reconnect = true;
    openSocket();
  }
});
fullscreen.addEventListener('click', async () => {
  try {
    if (document.fullscreenElement) await document.exitFullscreen();
    else await stage.requestFullscreen();
    video.focus();
  } catch (error) {
    state.textContent = error.message;
  }
});
openSocket();
