'use strict';

const dexFiles = (() => {
  const panel = document.getElementById('files');
  const drop = document.getElementById('file-drop');
  const picker = document.getElementById('file-picker');
  const choose = document.getElementById('file-choose');
  const uploadStatus = document.getElementById('upload-status');
  const cancel = document.getElementById('file-cancel');
  const incoming = document.getElementById('file-incoming');
  const downloadName = document.getElementById('download-name');
  const download = document.getElementById('file-download');
  const decline = document.getElementById('file-decline');
  const maxSize = 256 * 1024 * 1024;
  let token;
  let send;
  let file;
  let uploadId;
  let uploadSequence = 0;
  let outgoingRequest;
  let approvalTimeout;
  let received;
  let receiveTimeout;

  function showUpload(message) {
    uploadStatus.textContent = message || '';
  }

  function clearUpload(message) {
    clearTimeout(approvalTimeout);
    file = undefined;
    uploadId = undefined;
    outgoingRequest = undefined;
    cancel.hidden = true;
    choose.disabled = false;
    picker.value = '';
    showUpload(message);
  }

  function clearDownload() {
    clearTimeout(receiveTimeout);
    received = undefined;
    incoming.hidden = true;
    download.removeAttribute('href');
  }

  function reset() {
    token = undefined;
    outgoingRequest?.abort();
    clearUpload();
    clearDownload();
    panel.hidden = true;
    drop.classList.remove('over');
  }

  function connect(session, emit) {
    reset();
    token = session;
    send = emit;
    panel.hidden = false;
  }

  function offer(files) {
    if (!token || file) return;
    if (files.length !== 1) {
      showUpload(dexText("Mỗi lượt chỉ gửi một file.", "Send one file at a time."));
      return;
    }
    const selected = files[0];
    if (selected.size > maxSize) {
      showUpload(dexText("File vượt quá 256 MB.", "The file exceeds 256 MB."));
      return;
    }
    file = selected;
    choose.disabled = true;
    cancel.hidden = false;
    showUpload(dexText("Chờ xác nhận trong mục Truyền file trên điện thoại.", "Waiting for approval in File transfer on the phone."));
    send({type: 'file-upload-offer', name: selected.name, size: selected.size, request: ++uploadSequence});
    approvalTimeout = setTimeout(() => {
      send({type: 'file-upload-cancel', id: uploadId || ''});
      clearUpload(dexText("Điện thoại chưa xác nhận. Hãy gửi lại.", "The phone did not approve the file. Try sending it again."));
    }, 120_000);
  }

  async function upload(id) {
    clearTimeout(approvalTimeout);
    const active = new AbortController();
    outgoingRequest = active;
    try {
      const response = await fetch('/files/upload/' + id, {
        method: 'POST',
        headers: {Authorization: 'Bearer ' + token, 'Content-Type': 'application/octet-stream'},
        body: file,
        signal: active.signal,
      });
      if (outgoingRequest === active) {
        clearUpload(response.ok ? dexText("Đã lưu vào Download/DeX Web trên điện thoại.", "Saved to Download/DeX Web on the phone.") : dexText("Gửi file thất bại.", "File transfer failed."));
      }
    } catch (error) {
      if (outgoingRequest === active) clearUpload(dexText("Đã ngắt hoặc hủy lượt gửi.", "The transfer was interrupted or canceled."));
    }
  }

  async function offerDownload(data) {
    clearDownload();
    const session = token;
    received = data;
    try {
      const response = await fetch('/files/session', {
        method: 'POST',
        headers: {Authorization: 'Bearer ' + session},
      });
      if (token !== session || received !== data) return;
      if (!response.ok) throw new Error();
      downloadName.textContent = data.name +
        (data.size < 1024 ? ` · ${data.size} B` : ` · ${(data.size / 1024).toFixed(1)} KB`);
      download.href = '/files/download/' + data.id;
      download.download = data.name;
      incoming.hidden = false;
      receiveTimeout = setTimeout(clearDownload, 120_000);
    } catch (error) {
      if (token === session && received === data) {
        send({type: 'file-download-decline', id: data.id});
        clearDownload();
        showUpload(dexText("Không mở được lượt tải file.", "Could not start the file transfer."));
      }
    }
  }

  function onMessage(data) {
    if (!token) return;
    switch (data.type) {
      case 'file-upload-pending':
        if (file && data.request === uploadSequence) uploadId = data.id;
        break;
      case 'file-upload-approved':
        if (file && uploadId === data.id) {
          showUpload(dexText("Đang gửi file…", "Sending file…"));
          upload(data.id);
        }
        break;
      case 'file-upload-rejected':
        if (uploadId === data.id) clearUpload(dexText("Điện thoại đã từ chối file.", "The phone declined the file."));
        break;
      case 'file-download-offer':
        offerDownload(data);
        break;
      case 'file-download-complete':
        if (received?.id === data.id) clearDownload();
        break;
      case 'file-error':
        if (file && Number(data.description) === uploadSequence) clearUpload(data.value);
        break;
    }
  }

  choose.addEventListener('click', () => picker.click());
  picker.addEventListener('change', () => offer(picker.files));
  cancel.addEventListener('click', () => {
    if (token) send({type: 'file-upload-cancel', id: uploadId || ''});
    outgoingRequest?.abort();
    clearUpload(dexText("Đã hủy lượt gửi.", "Transfer canceled."));
  });
  for (const event of ['dragenter', 'dragover']) {
    drop.addEventListener(event, (e) => {
      if (!e.dataTransfer.types.includes('Files')) return;
      e.preventDefault();
      if (token && !file) {
        e.dataTransfer.dropEffect = 'copy';
        drop.classList.add('over');
      }
    });
  }
  drop.addEventListener('dragleave', (e) => {
    if (!drop.contains(e.relatedTarget)) drop.classList.remove('over');
  });
  drop.addEventListener('drop', (e) => {
    e.preventDefault();
    drop.classList.remove('over');
    offer(e.dataTransfer.files);
  });
  // Prevent a file dropped elsewhere in the page from replacing the desktop tab.
  for (const event of ['dragover', 'drop']) {
    window.addEventListener(event, (e) => {
      if (e.dataTransfer?.types.includes('Files')) e.preventDefault();
    });
  }
  decline.addEventListener('click', () => {
    if (received && token) send({type: 'file-download-decline', id: received.id});
    clearDownload();
  });
  download.addEventListener('dragstart', (e) => {
    if (received) {
      e.dataTransfer.setData('DownloadURL', `application/octet-stream:${received.name}:${download.href}`);
      e.dataTransfer.setData('text/uri-list', download.href);
      e.dataTransfer.effectAllowed = 'copy';
    }
  });

  return {connect, onMessage, reset};
})();
