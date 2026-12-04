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
const sound = byId('sound');
const fullscreen = byId('fullscreen');
const state = byId('state');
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
let audioContext;
let audioAvailable = false;
let soundEnabled = false;
let audioTime = 0;
const scheduledAudio = new Set();

function resetAudio() {
  audioTime = 0;
  for (const node of scheduledAudio) node.stop();
  scheduledAudio.clear();
}

function setAudioAvailable(available) {
  audioAvailable = available;
  sound.hidden = !available;
  sound.textContent = soundEnabled ? 'Tắt tiếng' : 'Bật tiếng';
  if (!available) resetAudio();
}

function audioFrame(packet) {
  if (!audioAvailable || !soundEnabled || audioContext?.state !== 'running') return;
  const rate = 48000;
  const bytes = new DataView(packet);
  const frames = (bytes.byteLength - 4) / 4;
  if (!Number.isInteger(frames) || frames <= 0 || frames > rate / 10) return;
  const now = audioContext.currentTime;
  if (audioTime - now > 0.35) return;
  const audio = audioContext.createBuffer(2, frames, rate);
  for (let channel = 0; channel < 2; channel++) {
    const output = audio.getChannelData(channel);
    for (let i = 0; i < frames; i++) output[i] = bytes.getInt16(4 + i * 4 + channel * 2, true) / 32768;
  }
  const node = audioContext.createBufferSource();
  node.buffer = audio;
  node.connect(audioContext.destination);
  node.onended = () => scheduledAudio.delete(node);
  scheduledAudio.add(node);
  if (audioTime <= now) audioTime = now + 0.10;
  node.start(audioTime);
  audioTime += audio.duration;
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
  chunks = [];
  queuedBytes = 0;
  video.removeAttribute('src');
  video.load();
  if (previous) URL.revokeObjectURL(previous);
}

function failVideo(message) {
  if (!media && !paired) return;
  cleanVideo();
  show('Không phát được video', message);
  stopConnecting();
}

function openVideo(codec) {
  cleanVideo();
  const format = `video/mp4; codecs="${codec}"`;
  if (!window.MediaSource?.isTypeSupported(format)) {
    failVideo('Chrome này không hỗ trợ H.264 qua Media Source Extensions.');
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
      source.addEventListener('error', () => failVideo('Chrome đã từ chối fragment H.264.'));
      append();
    } catch (error) {
      failVideo(error.message);
    }
  }, {once: true});
  video.src = objectUrl;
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
  queuedBytes += data.byteLength;
  if (queuedBytes > 8 * 1024 * 1024 || chunks.length >= 120) {
    failVideo('Bộ đệm đầy. Kết nối lại hoặc giảm độ phân giải, bitrate, FPS.');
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
    case 'starting':
      starting = true;
      show('Điện thoại đang mở DeX', 'Đã kết nối tới máy chủ. Đang đợi video từ điện thoại.');
      state.textContent = 'Đang khởi tạo';
      break;
    case 'capture-failed':
      dexFiles.reset();
      starting = false;
      closeSocket();
      paired = false;
      cleanVideo();
      show('Phiên DeX đã dừng', 'Xem trạng thái trên điện thoại và bấm Dừng phiên trước khi thử lại.');
      state.textContent = 'Lỗi phiên DeX';
      break;
    case 'pair-required':
      starting = false;
      saveToken('');
      show('Ghép nối trình duyệt', 'Mở DeX Web trên điện thoại để duyệt mã ghép nối.');
      pair.hidden = false;
      pair.disabled = false;
      state.textContent = 'Cần ghép nối';
      connect.textContent = 'Ngắt kết nối';
      connect.disabled = false;
      break;
    case 'pair-code':
      show('Xác nhận trên điện thoại', 'Chọn Cho phép nếu mã trên điện thoại trùng với mã này.');
      code.hidden = false;
      code.textContent = data.value;
      state.textContent = 'Đang chờ phê duyệt';
      break;
    case 'ready':
      starting = false;
      paired = true;
      connect.textContent = 'Ngắt kết nối';
      connect.disabled = false;
      saveToken(data.value);
      dexFiles.connect(data.value, send);
      state.textContent = data.description;
      show('Đang đợi video', 'Điện thoại đang gửi khung hình H.264 đầu tiên.');
      break;
    case 'video':
      openVideo(data.value);
      break;
    case 'audio-active':
      setAudioAvailable(true);
      break;
    case 'audio-off':
      setAudioAvailable(false);
      break;
    case 'error':
      show('Chưa kết nối', data.value);
      connect.textContent = 'Ngắt kết nối';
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
  send({type: 'hello', token: browserToken});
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
    connect.textContent = 'Kết nối';
    connect.disabled = false;
    show('Đã ngắt kết nối', 'Chọn Kết nối để mở lại.');
  }
}

function openSocket() {
  retryTimer = 0;
  if (ws?.readyState === WebSocket.OPEN || ws?.readyState === WebSocket.CONNECTING) return;
  show('Đang kết nối với điện thoại', 'Điện thoại phải đang mở khóa và cùng mạng.');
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
      else send({type: 'ping'});
    }, 2000);
  });
  active.addEventListener('message', (event) => {
    if (ws !== active) return;
    if (typeof event.data === 'string') onText(JSON.parse(event.data));
    else if (paired) {
      if (event.data.byteLength >= 4 && new DataView(event.data).getUint32(0) === 0x44584131) {
        audioFrame(event.data);
      } else frame(event.data);
    }
  });
  active.addEventListener('close', () => {
    if (ws !== active) return;
    clearInterval(heartbeat);
    ws = undefined;
    setAudioAvailable(false);
    dexFiles.reset();
    paired = false;
    resetInput();
    cleanVideo();
    connect.textContent = 'Kết nối';
    connect.disabled = false;
    state.textContent = 'Đã ngắt kết nối';
    if (reconnect && browserToken) {
      show('Đang chờ phiên DeX Web', 'Mở phiên trên điện thoại. Tab này sẽ tự kết nối lại.');
      connect.textContent = 'Dừng tự kết nối';
      retryTimer = setTimeout(openSocket, 3000);
    } else if (!['Không phát được video', 'Phiên DeX đã dừng'].includes(notice.textContent)) {
      show('Đã ngắt kết nối', 'Chọn Kết nối để quay lại phiên đang chạy trên điện thoại.');
    }
  });
}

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
video.addEventListener('playing', receivedFrame);
video.addEventListener('error', () => failVideo(video.error?.message || 'Lỗi bộ giải mã video.'));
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
sound.addEventListener('click', async () => {
  if (soundEnabled) {
    soundEnabled = false;
    resetAudio();
    sound.textContent = 'Bật tiếng';
    return;
  }
  try {
    audioContext ||= new AudioContext();
    await audioContext.resume();
    soundEnabled = true;
    sound.textContent = 'Tắt tiếng';
  } catch (_) {
    state.textContent = 'Trình duyệt chưa cho phép phát âm thanh.';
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
