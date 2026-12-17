'use strict';
/* LensKai — camera for KaiOS 2.5+ (Gecko 48 compatible: promises only, no CSS grid) */

function $(s){ return document.querySelector(s); }
function $$(s){ return Array.prototype.slice.call(document.querySelectorAll(s)); }
function pad(n){ return (n < 10 ? '0' : '') + n; }

var RES = [
  { w:640,  h:480,  label:'640 × 480'  },
  { w:1280, h:960,  label:'1280 × 960' },
  { w:1600, h:1200, label:'1600 × 1200' }
];
var TIMERS = [0, 3, 5, 10];
var FLASH_LABEL = ['OFF', 'ON', 'AUTO'];
var KEYMAP = { Left:'ArrowLeft', Right:'ArrowRight', Up:'ArrowUp', Down:'ArrowDown' };

var S = {
  screen:'vf', mode:'photo', facing:'environment', zoom:1, flash:0,
  recording:false, resIdx:1, grid:false, timerIdx:0, sound:true
};

var stream=null, recorder=null, chunks=[], recTimer=null, recSecs=0;
var countdownTimer=null, zoomHideTimer=null, toastTimer=null, delTimer=null;
var resAtOpen=1;
var gal = { tab:'photo', items:{photo:[],video:[]}, sel:{photo:0,video:0}, delArmed:false };
var viewer = { item:null, url:null, video:null, confirmDel:false };
var setSel = 0;
var thumbCache = {};
var AC = null;

var VIDEO_IC = 'data:image/svg+xml;utf8,' + encodeURIComponent(
  '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">' +
  '<rect width="24" height="24" fill="#1a2129"/>' +
  '<rect x="2.5" y="7" width="13" height="10" rx="2" fill="none" stroke="#8b96a3" stroke-width="1.5"/>' +
  '<path d="M15.5 12l6-3.4v6.8l-6-3.4z" fill="#8b96a3"/></svg>');

/* ── tiny audio feedback ─────────────────────────── */
function tone(f, d, type, g){
  if (!S.sound) return;
  try{
    AC = AC || new (window.AudioContext || window.webkitAudioContext)();
    var o = AC.createOscillator(), ga = AC.createGain();
    o.type = type || 'square'; o.frequency.value = f; ga.gain.value = g || 0.04;
    o.connect(ga); ga.connect(AC.destination); o.start();
    ga.gain.exponentialRampToValueAtTime(0.0001, AC.currentTime + (d || 0.05));
    o.stop(AC.currentTime + (d || 0.05) + 0.02);
  }catch(e){}
}

/* ── prefs ───────────────────────────────────────── */
function loadPrefs(){
  try{
    var p = JSON.parse(localStorage.getItem('lenskai') || '{}');
    if (p.resIdx   != null) S.resIdx   = Math.min(p.resIdx, RES.length - 1);
    if (p.timerIdx != null) S.timerIdx = Math.min(p.timerIdx, TIMERS.length - 1);
    if (p.grid     != null) S.grid     = !!p.grid;
    if (p.sound    != null) S.sound    = !!p.sound;
  }catch(e){}
}
function savePrefs(){
  localStorage.setItem('lenskai', JSON.stringify({
    resIdx:S.resIdx, timerIdx:S.timerIdx, grid:S.grid, sound:S.sound
  }));
}

/* ── camera lifecycle ────────────────────────────── */
function gUM(c){
  if (navigator.mediaDevices && navigator.mediaDevices.getUserMedia)
    return navigator.mediaDevices.getUserMedia(c);
  var legacy = navigator.getUserMedia || navigator.mozGetUserMedia || navigator.webkitGetUserMedia;
  if (legacy) return new Promise(function(res, rej){ legacy.call(navigator, c, res, rej); });
  return Promise.reject({ name:'no-getUserMedia' });
}

function startCamera(){
  stopCamera();
  $('#err').classList.add('hidden');
  var res = RES[S.resIdx];
  var video = { facingMode:S.facing, width:{ideal:res.w}, height:{ideal:res.h} };
  function attempt(audio){
    gUM({ video:video, audio:audio }).then(function(st){
      stream = st; onStream();
    }).catch(function(err){
      if (audio) return attempt(false);
      failCamera(err);
    });
  }
  attempt(S.mode === 'video');
}
function onStream(){
  var v = $('#vf');
  v.srcObject = stream;
  var p = v.play(); if (p && p.catch) p.catch(function(){});
  applyZoom(true); applyTorch();
}
function failCamera(err){
  var n = (err && err.name) || String(err), msg = 'Camera unavailable';
  if (n === 'NotAllowedError' || n === 'PERMISSION_DENIED') msg = 'Camera permission denied';
  else if (n === 'NotFoundError' || n === 'no-getUserMedia') msg = 'No camera found on this device';
  else if (n === 'NotReadableError') msg = 'Camera is busy';
  $('#err-msg').textContent = msg;
  $('#err').classList.remove('hidden');
}
function stopCamera(){
  cancelCountdown();
  if (S.recording) stopRecording(false);
  if (stream){ stream.getTracks().forEach(function(t){ t.stop(); }); stream = null; }
  var v = $('#vf'); if (v) v.srcObject = null;
}
function applyTorch(){
  if (!stream) return;
  var track = stream.getVideoTracks()[0];
  if (!track || !track.applyConstraints) return;
  try{
    var r = track.applyConstraints({ advanced:[{ torch: S.flash === 1 }] });
    if (r && r.catch) r.catch(function(){});
  }catch(e){}
}

/* ── viewfinder state ────────────────────────────── */
function applyZoom(silent){
  var v = $('#vf');
  v.style.transform = (S.facing === 'user' ? 'scaleX(-1) ' : '') + 'scale(' + S.zoom + ')';
  $('#chip-zoom').textContent = S.zoom.toFixed(1) + '\u00d7';
  if (silent) return;
  $('#zoomfill').style.height = Math.round((S.zoom - 1) / 2 * 100) + '%';
  var rail = $('#zoomrail'); rail.classList.remove('hidden');
  clearTimeout(zoomHideTimer);
  zoomHideTimer = setTimeout(function(){ rail.classList.add('hidden'); }, 1500);
}
function zoomBy(d){
  S.zoom = Math.max(1, Math.min(3, Math.round((S.zoom + d) * 4) / 4));
  applyZoom(false); tone(700, 0.03, 'square', 0.03);
}
function setIcon(use, id){ use.setAttribute('xlink:href', id); use.setAttribute('href', id); }
function setMode(m){
  if (S.mode === m || S.recording) return;
  cancelCountdown();
  S.mode = m;
  var chip = $('#chip-mode');
  chip.classList.toggle('video', m === 'video');
  $('#scr-vf').classList.toggle('video', m === 'video');
  setIcon(chip.querySelector('use'), m === 'video' ? '#i-video' : '#i-photo');
  $('#mode-label').textContent = m === 'video' ? 'VIDEO' : 'PHOTO';
  tone(m === 'video' ? 600 : 760, 0.05);
  startCamera();
}
function flip(){
  if (S.recording){ toast('Stop recording first'); return; }
  cancelCountdown();
  S.facing = S.facing === 'environment' ? 'user' : 'environment';
  startCamera();
}
function cycleFlash(){
  S.flash = (S.flash + 1) % 3;
  $('#chip-flash').classList.toggle('off', S.flash === 0);
  $('#flash-a').classList.toggle('hidden', S.flash !== 2);
  toast('Flash: ' + FLASH_LABEL[S.flash]);
  applyTorch(); tone(760, 0.03);
}
function toggleGrid(){
  S.grid = !S.grid;
  $('#grid').classList.toggle('hidden', !S.grid);
  savePrefs();
  toast('Grid ' + (S.grid ? 'On' : 'Off'));
}
function cycleTimer(){
  S.timerIdx = (S.timerIdx + 1) % TIMERS.length;
  savePrefs();
  toast('Timer ' + TIMERS[S.timerIdx] + 's');
}

/* ── capture: photo ──────────────────────────────── */
function shutter(){
  if (S.screen !== 'vf') return;
  var btn = $('#btn-shutter');
  btn.classList.add('press');
  setTimeout(function(){ btn.classList.remove('press'); }, 160);
  if (S.mode === 'video'){ S.recording ? stopRecording(false) : startRecording(); return; }
  if (countdownTimer) return;
  var t = TIMERS[S.timerIdx];
  if (t > 0) runCountdown(t, capturePhoto); else capturePhoto();
}
function runCountdown(secs, done){
  var el = $('#countdown'); el.classList.remove('hidden');
  var n = secs;
  (function tick(){
    if (n <= 0){ el.classList.add('hidden'); countdownTimer = null; done(); return; }
    el.textContent = n;
    el.classList.remove('pop'); void el.offsetWidth; el.classList.add('pop');
    tone(n === 1 ? 880 : 620, 0.07);
    n--; countdownTimer = setTimeout(tick, 1000);
  })();
}
function cancelCountdown(){
  if (countdownTimer){ clearTimeout(countdownTimer); countdownTimer = null; }
  $('#countdown').classList.add('hidden');
}
function canvasBlob(cnv, type, q){
  return new Promise(function(res){
    if (cnv.toBlob){ cnv.toBlob(function(b){ res(b); }, type, q); return; }
    var d = cnv.toDataURL(type, q), bin = atob(d.split(',')[1]);
    var u8 = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
    res(new Blob([u8], { type:type }));
  });
}
function capturePhoto(){
  var v = $('#vf');
  if (!v.videoWidth){ toast('Camera not ready'); return; }
  fireFx(); tone(1200, 0.05, 'square', 0.06);
  var ret = $('#reticle');
  ret.classList.remove('pulse'); void ret.offsetWidth; ret.classList.add('pulse');

  var vw = v.videoWidth, vh = v.videoHeight;
  var sw = vw / S.zoom, sh = vh / S.zoom;
  var cw = Math.round(sw), ch = Math.round(sh);
  var cnv = document.createElement('canvas'); cnv.width = cw; cnv.height = ch;
  var ctx = cnv.getContext('2d');
  if (S.facing === 'user'){ ctx.translate(cw, 0); ctx.scale(-1, 1); }
  ctx.drawImage(v, (vw - sw) / 2, (vh - sh) / 2, sw, sh, 0, 0, cw, ch);

  canvasBlob(cnv, 'image/jpeg', 0.92).then(function(b){
    if (!b){ toast('Capture failed'); return; }
    saveBlob(b, 'pictures', stamp('IMG') + '.jpg', function(){
      toast('Saved to Pictures');
      setLastThumb(cnv.toDataURL('image/jpeg', 0.5));
    });
  });
}
function stamp(prefix){
  var d = new Date();
  return prefix + '_' + d.getFullYear() + pad(d.getMonth()+1) + pad(d.getDate()) +
    '_' + pad(d.getHours()) + pad(d.getMinutes()) + pad(d.getSeconds());
}

/* ── capture: video ──────────────────────────────── */
function pickMime(){
  if (!window.MediaRecorder || !MediaRecorder.isTypeSupported) return '';
  var c = ['video/mp4;codecs=avc1.42E01E,mp4a.40.2','video/mp4','video/webm;codecs=h264,opus',
           'video/webm;codecs=vp8,opus','video/webm'];
  for (var i = 0; i < c.length; i++){
    try{ if (MediaRecorder.isTypeSupported(c[i])) return c[i]; }catch(e){}
  }
  return '';
}
function startRecording(){
  if (!stream) return;
  if (!window.MediaRecorder){ toast('Recording not supported'); return; }
  chunks = [];
  var mime = pickMime();
  try{ recorder = new MediaRecorder(stream, mime ? { mimeType:mime } : undefined); }
  catch(e){ toast('Recording not supported'); return; }
  recorder.ondataavailable = function(e){ if (e.data && e.data.size) chunks.push(e.data); };
  recorder.onerror = function(){ stopRecording(true); toast('Recording error'); };
  recorder.onstop = function(){ saveRecording(mime); };
  try{ recorder.start(1000); }catch(e){ toast('Recording failed'); return; }
  S.recording = true; recSecs = 0;
  $('#scr-vf').classList.add('recording');
  $('#rec').classList.remove('hidden');
  $('#rec-time').textContent = '00:00';
  recTimer = setInterval(function(){
    recSecs++;
    $('#rec-time').textContent = fmtTime(recSecs);
    if (recSecs >= 600) stopRecording(false);
  }, 1000);
  tone(980, 0.08);
}
function stopRecording(silent){
  if (!S.recording && !recorder){ recorder = null; return; }
  S.recording = false;
  clearInterval(recTimer);
  $('#scr-vf').classList.remove('recording');
  $('#rec').classList.add('hidden');
  if (recorder){ try{ recorder.stop(); }catch(e){ saveRecording(''); } }
  if (!silent) tone(660, 0.09);
}
function saveRecording(mime){
  var type = mime || (recorder && recorder.mimeType) || 'video/webm';
  var blob = new Blob(chunks, { type: type.split(';')[0] });
  chunks = []; recorder = null;
  if (!blob.size){ toast('Nothing recorded'); return; }
  var ext = type.indexOf('mp4') > -1 ? 'mp4' : 'webm';
  saveBlob(blob, 'videos', stamp('VID') + '.' + ext, function(){
    toast('Saved ' + fmtTime(recSecs) + ' video');
  });
}
function fmtTime(s){ return pad(Math.floor(s / 60)) + ':' + pad(s % 60); }
function fmtSize(b){ return b > 1048576 ? (b/1048576).toFixed(1)+' MB' : Math.max(1, Math.round(b/1024))+' KB'; }

/* ── storage ─────────────────────────────────────── */
function saveBlob(blob, area, name, ok){
  var ds = navigator.getDeviceStorage && navigator.getDeviceStorage(area);
  if (ds){
    var req = ds.addNamed(blob, name);
    req.onsuccess = function(){ ok && ok(name); };
    req.onerror = function(){
      var alt = name.replace(/(\.\w+)$/, '_' + (Date.now() % 10000) + '$1');
      var r2 = ds.addNamed(blob, alt);
      r2.onsuccess = function(){ ok && ok(alt); };
      r2.onerror = function(){ toast('Save failed'); };
    };
    return;
  }
  /* desktop testing fallback: download */
  var a = document.createElement('a');
  a.href = URL.createObjectURL(blob); a.download = name;
  document.body.appendChild(a); a.click(); a.parentNode.removeChild(a);
  ok && ok(name);
}
function setLastThumb(url){
  try{ localStorage.setItem('lenskai_last', url); }catch(e){}
  var box = $('#last-thumb'); box.innerHTML = '';
  var im = new Image(); im.src = url; box.appendChild(im);
}

/* ── UI helpers ──────────────────────────────────── */
function toast(msg){
  var t = $('#toast');
  t.textContent = msg;
  t.classList.remove('hidden');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(function(){ t.classList.add('hidden'); }, 1800);
}
function fireFx(){
  var fx = $('#fx');
  fx.classList.remove('fire'); void fx.offsetWidth; fx.classList.add('fire');
}
function showScreen(name){
  $$('.screen').forEach(function(el){ el.classList.remove('active'); });
  S.screen = name;
  $('#scr-' + name).classList.add('active');
  if (name === 'vf' && !stream) startCamera();
  tickClock();
}
function tickClock(){
  var d = new Date();
  $('#chip-clock').textContent = pad(d.getHours()) + ':' + pad(d.getMinutes());
}

/* ── gallery ─────────────────────────────────────── */
function openGallery(){
  if (S.recording){ toast('Stop recording first'); return; }
  gal.delArmed = false;
  showScreen('gal');
  loadStores();
}
function closeGallery(){ gal.delArmed = false; showScreen('vf'); }
function setTab(t){
  if (gal.tab === t) return;
  gal.tab = t;
  renderGal();
}
function loadStores(){
  gal.items = { photo:[], video:[] };
  $('#gal-load').classList.remove('hidden');
  $('#gal-grid').innerHTML = '';
  var pending = 2;
  var done = function(){
    if (--pending === 0){
      $('#gal-load').classList.add('hidden');
      renderGal();
    }
  };
  enumerateStore('pictures', ['jpg','jpeg','png'], 'photo', done);
  enumerateStore('videos',   ['mp4','webm','3gp','3gpp','ogg'], 'video', done);
}
function enumerateStore(area, exts, kind, done){
  var ds = navigator.getDeviceStorage && navigator.getDeviceStorage(area);
  if (!ds){ done(); return; }
  function finish(){
    gal.items[kind].sort(function(a,b){
      return ((b.lastModified || (b.lastModifiedDate && b.lastModifiedDate.getTime()) || 0) -
              (a.lastModified || (a.lastModifiedDate && a.lastModifiedDate.getTime()) || 0));
    });
    gal.items[kind] = gal.items[kind].slice(0, 90);
    done();
  }
  var req = ds.enumerate();
  req.onsuccess = function(){
    var f = this.result;
    if (f){
      var ext = String(f.name || '').split('.').pop().toLowerCase();
      if (exts.indexOf(ext) > -1) gal.items[kind].push(f);
      try{ this.continue(); }catch(e){ finish(); return; }
      return;
    }
    finish();
  };
  req.onerror = finish;
}
function renderGal(){
  var tab = gal.tab, items = gal.items[tab];
  $('#cnt-p').textContent = gal.items.photo.length;
  $('#cnt-v').textContent = gal.items.video.length;
  $$('#tabs .tab').forEach(function(t){
    t.classList.toggle('on', t.getAttribute('data-t') === tab);
  });
  var grid = $('#gal-grid'); grid.innerHTML = '';
  $('#gal-empty').classList.toggle('hidden', items.length > 0);
  $('#gal-soft-r').textContent = items.length ? 'Delete' : '';
  if (gal.sel[tab] >= items.length) gal.sel[tab] = Math.max(0, items.length - 1);
  items.forEach(function(f, i){
    var c = document.createElement('div');
    c.className = 'cell';
    c.style.animationDelay = Math.min(i * 12, 300) + 'ms';
    if (tab === 'video'){
      var b = document.createElement('span');
      b.className = 'vbadge'; b.textContent = '\u25b6';
      c.appendChild(b);
    }
    grid.appendChild(c);
    makeThumb(f, tab).then(function(url){
      if (url) c.style.backgroundImage = 'url("' + url + '")';
    });
  });
  markGal();
}
function makeThumb(f, tab){
  var key = tab + ':' + (f.name || '') + ':' + (f.lastModified || 0);
  if (thumbCache[key]) return Promise.resolve(thumbCache[key]);
  if (tab === 'video'){ thumbCache[key] = VIDEO_IC; return Promise.resolve(VIDEO_IC); }
  return new Promise(function(res){
    function fallback(){
      try{
        var u = URL.createObjectURL(f);
        thumbCache[key] = u; res(u);
      }catch(e){ thumbCache[key] = ''; res(''); }
    }
    if (f.getThumbnail){
      try{
        var q = f.getThumbnail();
        q.onsuccess = function(){
          if (q.result){
            try{
              var u = URL.createObjectURL(q.result);
              thumbCache[key] = u; res(u);
            }catch(e){ fallback(); }
          } else fallback();
        };
        q.onerror = fallback;
        return;
      }catch(e){ fallback(); return; }
    }
    fallback();
  });
}
function markGal(){
  var items = gal.items[gal.tab];
  if (gal.sel[gal.tab] >= items.length) gal.sel[gal.tab] = Math.max(0, items.length - 1);
  var cells = $$('.cell');
  cells.forEach(function(c, i){ c.classList.toggle('sel', i === gal.sel[gal.tab]); });
  if (cells.length){
    var cur = cells[gal.sel[gal.tab]];
    if (cur && cur.scrollIntoView) cur.scrollIntoView({ block:'nearest' });
  }
}
function moveGal(dx, dy){
  var items = gal.items[gal.tab];
  if (!items.length) return;
  var cols = 3, i = gal.sel[gal.tab];
  var row = Math.floor(i / cols), col = i % cols;
  var rows = Math.max(1, Math.ceil(items.length / cols));
  if (dy){
    row += dy;
    if (row < 0) row = rows - 1;
    if (row >= rows) row = 0;
  }
  if (dx){
    col += dx;
    if (col < 0){ row--; col = 0; }
    if (col >= cols){ row++; col = cols - 1; }
    if (row < 0) row = rows - 1;
    if (row >= rows) row = 0;
  }
  var ni = row * cols + col;
  if (ni > items.length - 1) ni = items.length - 1;
  if (ni < 0) ni = 0;
  if (ni === gal.sel[gal.tab]) return;
  gal.sel[gal.tab] = ni;
  gal.delArmed = false;
  markGal();
}
function deleteSelected(){
  var items = gal.items[gal.tab];
  if (!items.length){ toast('Nothing to delete'); return; }
  if (!gal.delArmed){
    gal.delArmed = true;
    toast('Delete · press again');
    clearTimeout(delTimer);
    delTimer = setTimeout(function(){ gal.delArmed = false; }, 3000);
    return;
  }
  gal.delArmed = false;
  var f = items[gal.sel[gal.tab]];
  var ds = navigator.getDeviceStorage && navigator.getDeviceStorage(
    gal.tab === 'video' ? 'videos' : 'pictures');
  if (!ds){ toast('Storage unavailable'); return; }
  var req = ds.delete(f.name);
  req.onsuccess = function(){ toast('Deleted'); loadStores(); };
  req.onerror  = function(){ toast('Delete failed'); };
}
function galKeys(e){
  var k = e.key, handled = true;
  if (k === 'SoftLeft' || k === 'Backspace' || k === 'Back') closeGallery();
  else if (k === 'SoftRight') deleteSelected();
  else if (k === 'ArrowLeft')  moveGal(-1, 0);
  else if (k === 'ArrowRight') moveGal(1, 0);
  else if (k === 'ArrowUp')    moveGal(0, -1);
  else if (k === 'ArrowDown')  moveGal(0, 1);
  else if (k === 'Enter')      openViewer();
  else if (k === '1')          setTab('photo');
  else if (k === '2')          setTab('video');
  else handled = false;
  if (handled) e.preventDefault();
}

/* ── viewer ──────────────────────────────────────── */
function openViewer(){
  var items = gal.items[gal.tab];
  if (!items.length) return;
  var f = items[gal.sel[gal.tab]];
  viewer.item = f;
  viewer.confirmDel = false;
  var stage = $('#view-stage');
  stage.innerHTML = '';
  if (gal.tab === 'video'){
    var v = document.createElement('video');
    v.controls = true;
    v.src = URL.createObjectURL(f);
    stage.appendChild(v);
    viewer.video = v;
  } else {
    var im = document.createElement('img');
    im.src = URL.createObjectURL(f);
    stage.appendChild(im);
    viewer.video = null;
  }
  showScreen('view');
  var t = f.lastModifiedDate || (f.lastModified ? new Date(f.lastModified) : null);
  var ds = t ? t.getFullYear() + '-' + pad(t.getMonth() + 1) + '-' + pad(t.getDate()) : '';
  $('#view-meta').textContent = (f.name || '') + '  ·  ' + fmtSize(f.size || 0) + (ds ? '  ·  ' + ds : '');
}
function viewerMove(d){
  var items = gal.items[gal.tab];
  var i = gal.sel[gal.tab] + d;
  if (i < 0) i = items.length - 1;
  if (i > items.length - 1) i = 0;
  gal.sel[gal.tab] = i;
  openViewer();
}
function deleteViewed(){
  if (!viewer.item){ closeViewer(); return; }
  if (!viewer.confirmDel){
    viewer.confirmDel = true;
    toast('Delete · press again');
    return;
  }
  var ds = navigator.getDeviceStorage && navigator.getDeviceStorage(
    gal.tab === 'video' ? 'videos' : 'pictures');
  if (!ds){ toast('Storage unavailable'); return; }
  var f = viewer.item;
  var req = ds.delete(f.name);
  req.onsuccess = function(){
    toast('Deleted');
    viewer.item = null;
    showScreen('gal');
    loadStores();
  };
  req.onerror = function(){ toast('Delete failed'); };
}
function closeViewer(){
  if (viewer.video){ try{ viewer.video.pause(); }catch(e){} }
  showScreen('gal');
  loadStores();
}
function viewKeys(e){
  var k = e.key, handled = true;
  if (k === 'SoftLeft' || k === 'Backspace' || k === 'Back') closeViewer();
  else if (k === 'SoftRight') deleteViewed();
  else if (k === 'ArrowLeft')  viewerMove(-1);
  else if (k === 'ArrowRight') viewerMove(1);
  else if (k === 'Enter' && viewer.video){
    var v = viewer.video;
    try{ v.paused ? v.play() : v.pause(); }catch(err){}
  }
  else handled = false;
  if (handled) e.preventDefault();
}

/* ── settings ────────────────────────────────────── */
function showSettings(){
  setSel = 0;
  renderSettings();
  showScreen('set');
}
function settingRows(){
  return [
    { name:'Resolution', val:function(){ return RES[S.resIdx].label; },
      set:function(d){
        S.resIdx = (S.resIdx + d + RES.length) % RES.length;
        savePrefs(); startCamera();
      } },
    { name:'Timer', val:function(){ return TIMERS[S.timerIdx] + ' s'; },
      set:function(d){
        S.timerIdx = (S.timerIdx + d + TIMERS.length) % TIMERS.length;
        savePrefs();
      } },
    { name:'Grid', val:function(){ return S.grid ? 'On' : 'Off'; },
      set:function(){
        S.grid = !S.grid;
        savePrefs();
        $('#grid').classList.toggle('hidden', !S.grid);
        toast('Grid ' + (S.grid ? 'On' : 'Off'));
      } },
    { name:'Sound', val:function(){ return S.sound ? 'On' : 'Off'; },
      set:function(){ S.sound = !S.sound; savePrefs(); } }
  ];
}
function renderSettings(){
  var ul = $('#set-list'); ul.innerHTML = '';
  settingRows().forEach(function(r, i){
    var li = document.createElement('li');
    var k = document.createElement('span'); k.className = 'k'; k.textContent = r.name;
    var v = document.createElement('span'); v.className = 'v'; v.textContent = r.val();
    li.appendChild(k); li.appendChild(v);
    li.addEventListener('click', function(){ setSel = i; markSettings(); });
    ul.appendChild(li);
  });
  markSettings();
}
function markSettings(){
  $$('#set-list li').forEach(function(li, i){ li.classList.toggle('sel', i === setSel); });
}
function setMove(dy){
  var n = $$('#set-list li').length;
  if (!n) return;
  setSel = (setSel + dy + n) % n;
  markSettings();
  var li = $$('#set-list li')[setSel];
  if (li && li.scrollIntoView) li.scrollIntoView({ block:'nearest' });
}
function setChange(dir){
  var rows = settingRows();
  var r = rows[setSel];
  r.set(dir);
  var li = $$('#set-list li')[setSel];
  if (li) li.querySelector('.v').textContent = r.val();
  tone(760, 0.04);
}
function closeSettings(){ showScreen('vf'); }
function setKeys(e){
  var k = e.key, handled = true;
  if (k === 'SoftLeft' || k === 'Backspace' || k === 'Back') closeSettings();
  else if (k === 'SoftRight') setChange(1);
  else if (k === 'ArrowUp')    setMove(-1);
  else if (k === 'ArrowDown')  setMove(1);
  else if (k === 'ArrowRight') setChange(1);
  else if (k === 'ArrowLeft')  setChange(-1);
  else if (k === 'Enter')      setChange(1);
  else handled = false;
  if (handled) e.preventDefault();
}

/* ── keypad dispatch ─────────────────────────────── */
function vfKeys(e){
  var k = e.key, handled = true;
  if (k === 'SoftLeft') openGallery();
  else if (k === 'SoftRight') showSettings();
  else if (k === 'Enter'){
    if (!$('#err').classList.contains('hidden')) startCamera();
    else shutter();
  }
  else if (k === 'ArrowLeft' || k === 'ArrowRight')
    setMode(k === 'ArrowRight' ? 'video' : 'photo');
  else if (k === 'ArrowUp')   zoomBy(0.25);
  else if (k === 'ArrowDown') zoomBy(-0.25);
  else if (k === '1') toggleGrid();
  else if (k === '2') cycleTimer();
  else if (k === '3') flip();
  else if (k === '0') cycleFlash();
  else handled = false;
  if (handled) e.preventDefault();
}
document.addEventListener('keydown', function(e){
  var k = KEYMAP[e.key] || e.key;
  e.key = k;
  if (S.screen === 'vf')   vfKeys(e);
  else if (S.screen === 'gal')  galKeys(e);
  else if (S.screen === 'view') viewKeys(e);
  else if (S.screen === 'set')  setKeys(e);
});

/* ── boot ────────────────────────────────────────── */
function bindUI(){
  $('#btn-lib').addEventListener('click', openGallery);
  $('#btn-shutter').addEventListener('click', shutter);
  $('#btn-flip').addEventListener('click', flip);
  $('#chip-mode').addEventListener('click', function(){
    setMode(S.mode === 'photo' ? 'video' : 'photo');
  });
  $('#chip-flash').addEventListener('click', cycleFlash);
  $('#chip-zoom').addEventListener('click', function(){ S.zoom = 1; applyZoom(false); });
  $$('#tabs .tab').forEach(function(t){
    t.addEventListener('click', function(){ setTab(t.getAttribute('data-t')); });
  });
}
function init(){
  loadPrefs();
  bindUI();
  $('#grid').classList.toggle('hidden', !S.grid);
  $('#chip-flash').classList.toggle('off', S.flash === 0);
  tickClock();
  setInterval(tickClock, 30000);
  applyZoom(true);
  startCamera();
}
if (document.body) init();
else document.addEventListener('DOMContentLoaded', init);
