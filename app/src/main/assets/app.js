(function () {
  'use strict';

  // Android: file nằm ở thư mục riêng của app, đường dẫn do phần Java cung cấp
  var BRIDGE = window.AndroidBridge || null;
  var LITE = false;   // máy yếu: giao diện gọn, không hiệu ứng nặng
  try { LITE = !!BRIDGE.isLowEnd(); } catch (e) {}
  if (LITE) document.body.className = 'lite';
  function channelPath() { try { return BRIDGE.getPath(); } catch (e) { return ''; } }
  var API = 'https://api.vtvdigital.org/live-channel/v21.0/playback/source';
  var COLS = 6;       // số kênh mỗi hàng

  var channels = [];
  var lastText = '';         // nội dung channels.txt đã dùng gần nhất
  var chPending = false;     // có danh sách mới tải về trong lúc đang xem: áp dụng khi quay lại lưới
  var sel = 0;
  var playing = false;
  var playIdx = -1;
  var playToken = 0;
  var lastPlayAt = 0;
  var osdTimer = null;
  var msgTimer = null;

  var $ = function (id) { return document.getElementById(id); };
  var video = $('video');
  // Phát bằng ExoPlayer (Java) nếu có; không có (hoặc khởi tạo lỗi) thì dùng thẻ <video> của WebView
  var NATIVE_OK = false;   // máy có ExoPlayer dùng được
  try { NATIVE_OK = !!(BRIDGE.hasNativePlayer && BRIDGE.hasNativePlayer()); } catch (e) { NATIVE_OK = false; }
  // Lựa chọn của người dùng (nhớ lại cho lần sau): trình phát 'exo' | 'web', chất lượng 'auto' | 'best' | '1080' | '720' | '480' | '360'
  var QUALS = ['auto', 'best', '1080', '720', '480', '360'];
  var QNAME = { auto: 'Tự động', best: 'Cao nhất', '1080': '1080p', '720': '720p', '480': '480p', '360': '360p' };
  var plPref = lsGet('vtv_pl') === 'web' ? 'web' : 'exo';
  var qPref = lsGet('vtv_q') || 'auto';
  if (!QNAME[qPref]) qPref = 'auto';
  var NATIVE = NATIVE_OK && plPref === 'exo';   // true = đang phát bằng ExoPlayer
  var curRes = '';           // độ phân giải đang phát (vd 1920x1080), để hiện trên OSD
  var curSrc = '';
  function setNativeLook(on) { document.documentElement.className = on ? 'nv' : ''; }

  // Đã sẵn sàng gọi mạng chưa (có kết nối + DNS dùng được). Không có cầu nối thì coi như có.
  function isOnline() { try { return !!BRIDGE.isOnline(); } catch (e) { return true; } }
  // Chạy cb một lần khi box đã có mạng (hỏi lại mỗi 2 giây): box mới khởi động chưa nối mạng thì không ra lệnh API sớm
  function whenOnline(cb) {
    (function w() { if (isOnline()) cb(); else setTimeout(w, 2000); })();
  }

  // ---------- localStorage an toàn ----------
  function lsGet(k) { try { return window.localStorage.getItem(k); } catch (e) { return null; } }
  function lsSet(k, v) { try { window.localStorage.setItem(k, v); } catch (e) {} }

  function uuid() {
    return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, function (c) {
      var r = Math.random() * 16 | 0;
      return (c === 'x' ? r : (r & 3 | 8)).toString(16);
    });
  }
  var deviceId = lsGet('vtv_device_id');
  if (!deviceId) { deviceId = uuid(); lsSet('vtv_device_id', deviceId); }

  var nameCache = {};
  try { nameCache = JSON.parse(lsGet('vtv_names') || '{}') || {}; } catch (e) { nameCache = {}; }

  // ---------- Phân tích file ----------
  var RE_VTVGO = /vtvgo\.vn\/channel\/([A-Za-z0-9_-]+)/i;

  function cleanName(s) {
    s = (s || '').replace(/[\[\]\(\)]/g, ' ').replace(/[|,;:\-–—]+\s*$/, '').replace(/^\s*[|,;:\-–—]+/, '').trim();
    if (/vtv\s*go|vtvgo|trực tiếp/i.test(s)) return null; // tiêu đề trang, không phải tên kênh
    return s || null;
  }

  function parse(text) {
    var out = [];
    var lines = text.replace(/\r/g, '').split('\n');
    var pendingName = null;
    for (var i = 0; i < lines.length; i++) {
      var l = lines[i].replace(/^﻿/, '').trim();
      if (!l || l.charAt(0) === ';') continue;
      if (l.indexOf('#EXTINF') === 0) {
        var c = l.lastIndexOf(',');
        pendingName = c >= 0 ? cleanName(l.substring(c + 1)) : null;
        continue;
      }
      if (l.charAt(0) === '#') continue;
      var m = l.match(/https?:\/\/[^\s)\]"']+/i);
      if (!m) continue;
      var url = m[0];
      var name = cleanName(l.substring(0, m.index)) || pendingName;
      pendingName = null;
      var g = url.match(RE_VTVGO);
      var ch = { name: name, url: url, vtvgoId: g ? g[1] : null };
      if (!ch.name) {
        ch.name = (ch.vtvgoId && nameCache[ch.vtvgoId]) || (ch.vtvgoId ? 'Kênh ' + ch.vtvgoId : 'Kênh ' + (out.length + 1));
        ch.autoName = !!ch.vtvgoId && !nameCache[ch.vtvgoId];
      }
      out.push(ch);
    }
    return out;
  }


  // cb(list, reason)
  function loadChannels(cb) {
    var text = '';
    try { text = BRIDGE.readChannels(); } catch (e) { text = ''; }
    if (!text) { cb([], 'không đọc được file hoặc file trống'); return; }
    var list = parse(text);
    if (!list.length) { cb([], 'file không có link nào'); return; }
    lastText = text;
    cb(list, null);
  }

  // ---------- Gọi API vtvgo ----------
  // Ưu tiên gọi qua phía Java (không phụ thuộc quy tắc CORS/phiên bản WebView); nếu không được thì thử lại bằng XHR trong WebView.
  // cb(err, {sources:[url,...], name:string})

  // Đọc phản hồi JSON của API -> {err} hoặc {data}
  function parseSources(status, text) {
    if (status !== 200) return { err: 'API trả về mã ' + status };
    var j;
    try { j = JSON.parse(text); } catch (e) { return { err: 'Phản hồi API không đọc được' }; }
    var urls = [];
    var modes = (j && j.data && j.data.sourceModes) || [];
    for (var a = 0; a < modes.length; a++) {
      var ms = modes[a].multiSource || [];
      for (var b = 0; b < ms.length; b++) {
        var s = ms[b];
        if (s.drmTypeID && s.drmTypeID !== 'none') continue;
        if (s.manifestType && s.manifestType !== 'hls') continue;
        var src = s.sources || [];
        for (var c = 0; c < src.length; c++) {
          if (src[c].url && urls.indexOf(src[c].url) < 0) urls.push(src[c].url);
        }
      }
    }
    if (!urls.length) return { err: 'API không trả về nguồn phát nào cho kênh này' };
    return { data: { sources: urls, name: (j.data && j.data.channelName) || null } };
  }

  function apiBody(id) {
    return JSON.stringify({ channelId: String(id), platform: 'webPC', deviceId: deviceId });
  }

  // Gọi bằng XHR trong WebView. cb(status, text, errMsg)
  function xhrCall(id, cb) {
    var x = new XMLHttpRequest();
    var done = false;
    function finish(st, tx, er) { if (!done) { done = true; cb(st, tx, er); } }
    try {
      x.open('POST', API, true);
      x.setRequestHeader('Content-Type', 'application/json');
      x.timeout = 12000;
      x.ontimeout = function () { finish(0, '', 'quá thời gian chờ'); };
      x.onerror = function () { finish(0, '', 'không gọi được (mạng hoặc bị chặn)'); };
      x.onreadystatechange = function () {
        if (x.readyState !== 4) return;
        finish(x.status, x.responseText, x.status ? '' : 'WebView không nhận được phản hồi (mã 0)');
      };
      x.send(apiBody(id));
    } catch (e) { finish(0, '', 'lỗi ' + e); }
  }

  // Gọi qua Java. cb(status, text, errMsg); không có cầu nối thì trả status -1
  var apiCbs = {};
  var apiSeq = 0;
  window.nativeApiResult = function (token, status, text, err) {
    var f = apiCbs[token];
    if (!f) return;
    delete apiCbs[token];
    f(status, text, err);
  };
  function nativeCall(id, cb) {
    if (!BRIDGE || typeof BRIDGE.apiPost !== 'function') { cb(-1, '', 'không có cầu nối Java'); return; }
    var token = 'a' + (++apiSeq);
    apiCbs[token] = cb;
    try { BRIDGE.apiPost(token, API, apiBody(id)); }
    catch (e) { delete apiCbs[token]; cb(-1, '', 'lỗi cầu nối: ' + e); }
  }

  function fetchSources(id, cb) {
    var done = false;
    function finish(err, data) { if (!done) { done = true; cb(err, data); } }
    nativeCall(id, function (st1, tx1, er1) {
      var r1 = st1 > 0 ? parseSources(st1, tx1) : { err: 'Java: ' + er1 };
      if (r1.data) { finish(null, r1.data); return; }
      // Java không thành công: thử lại bằng WebView
      xhrCall(id, function (st2, tx2, er2) {
        var r2 = st2 > 0 ? parseSources(st2, tx2) : { err: 'WebView: ' + er2 };
        if (r2.data) { finish(null, r2.data); return; }
        finish(r1.err + ' | ' + r2.err);
      });
    });
  }

  // ---------- Màu ----------
  function hexRgb(h) {
    var m = /^#?([0-9a-f]{2})([0-9a-f]{2})([0-9a-f]{2})$/i.exec(h || '');
    return m ? [parseInt(m[1], 16), parseInt(m[2], 16), parseInt(m[3], 16)] : [60, 80, 110];
  }
  // t > 0: pha trắng, t < 0: pha đen
  function shade(c, t) {
    var o = [], i, v;
    for (i = 0; i < 3; i++) {
      v = t >= 0 ? c[i] + (255 - c[i]) * t : c[i] * (1 + t);
      o.push(Math.round(Math.max(0, Math.min(255, v))));
    }
    return 'rgba(' + o[0] + ',' + o[1] + ',' + o[2] + ',0.92)';
  }
  // Màu ô kênh: chọn ngẫu nhiên trong 12 tông (xếp theo vòng màu). Ô kề nhau (ngang, dọc, chéo)
  // phải cách nhau ít nhất 2 bậc trên vòng màu. Chọn lại mỗi lần khởi động.
  var PALETTE = ['#a83c3c', '#b0622a', '#8c7a22', '#5c8a28', '#2f8a45', '#1f8a78',
                 '#22809c', '#2f68a8', '#4250a8', '#6a44a4', '#93388f', '#a5366a'];
  var tileIdx = [];
  function chanColorOf(i) {
    while (tileIdx.length <= i) {
      var n = tileIdx.length, col = n % COLS, near = [];
      if (col > 0) near.push(n - 1, n - COLS - 1);
      near.push(n - COLS);
      if (col < COLS - 1) near.push(n - COLS + 1);
      var ok = [];
      for (var gap = 2; gap > 0 && !ok.length; gap--) {
        for (var c = 0; c < PALETTE.length; c++) {
          var good = true;
          for (var k = 0; k < near.length; k++) {
            if (near[k] < 0) continue;
            var d = Math.abs(c - tileIdx[near[k]]);
            if (Math.min(d, PALETTE.length - d) < gap) { good = false; break; }
          }
          if (good) ok.push(c);
        }
      }
      tileIdx.push(ok[Math.floor(Math.random() * ok.length)]);
    }
    return PALETTE[tileIdx[i]];
  }

  function paintTile(el, hex) {
    var c = hexRgb(hex);
    el.style.backgroundColor = shade(c, 0); // dự phòng cho WebView cũ không hiểu linear-gradient
    if (!LITE) el.style.background = 'linear-gradient(145deg,' + shade(c, 0.16) + ',' + shade(c, -0.2) + ')';
  }

  // ---------- Lưới kênh: một danh sách duy nhất, cuộn dọc ----------
  var chanRow = $('chanRow');
  var tileEls = [];     // [{el, lb}] theo số thứ tự kênh
  var shownSel = -1;

  function label(i) { return (i + 1) + '. ' + channels[i].name; }
  function setLabel(i) { if (tileEls[i]) tileEls[i].lb.textContent = label(i); }

  function render() {
    tileEls = [];
    shownSel = -1;
    var frag = document.createDocumentFragment();
    for (var i = 0; i < channels.length; i++) {
      var d = document.createElement('div');
      d.className = 'tl ch';
      var inn = document.createElement('div');
      inn.className = 'in';
      var sp = document.createElement('span');
      var lb = document.createElement('i');
      lb.className = 'lb';
      lb.textContent = label(i);
      sp.appendChild(lb);
      inn.appendChild(sp);
      d.appendChild(inn);
      paintTile(d, chanColorOf(i));
      (function (idx) {
        d.addEventListener('click', function () { if (!playing) play(idx); }, false);
      })(i);
      frag.appendChild(d);
      tileEls.push({ el: d, lb: lb });
    }
    chanRow.innerHTML = '';
    chanRow.appendChild(frag);
    updateSel();
  }

  // Cuộn mượt: mỗi khung hình tiến một phần quãng còn lại
  var raf = window.requestAnimationFrame || window.webkitRequestAnimationFrame ||
    function (f) { return setTimeout(f, 16); };
  var scrollTo = 0, scrolling = false, scrollPos = 0, lastFrame = 0;
  function scrollStep() {
    if (!scrolling) return;
    var t = new Date().getTime();
    var k = 1 - Math.pow(0.8, Math.min(100, t - lastFrame) / 16); // theo thời gian: máy chậm không bị lê
    lastFrame = t;
    scrollPos += (scrollTo - scrollPos) * k;
    if (Math.abs(scrollTo - scrollPos) < 1) { scrollPos = scrollTo; scrolling = false; }
    chanRow.scrollTop = Math.round(scrollPos);
    if (scrolling) raf(scrollStep);
  }
  // Giữ kênh đang chọn trong khung nhìn
  function showSel(instant) {
    var o = tileEls[sel];
    if (!o) return;
    var top = o.el.offsetTop, h = o.el.offsetHeight, view = chanRow.clientHeight;
    var cur = scrolling ? scrollTo : chanRow.scrollTop;
    var to = cur;
    if (top - 4 < cur) to = top - 4;
    else if (top + h + 14 > cur + view) to = top + h + 14 - view;
    to = Math.max(0, Math.min(to, chanRow.scrollHeight - view));
    if (instant) { scrolling = false; chanRow.scrollTop = to; return; }
    if (to === cur) return;
    scrollTo = to;
    if (!scrolling) { scrolling = true; scrollPos = chanRow.scrollTop; lastFrame = new Date().getTime(); raf(scrollStep); }
  }
  // Chạm vào lưới: dừng cuộn tự động, để ngón tay điều khiển
  chanRow.addEventListener('touchstart', function () { scrolling = false; }, false);

  // Lấy tên kênh thật cho các link không đặt tên (lần lượt, chạy nền)
  function resolveNames() {
    var q = [];
    for (var i = 0; i < channels.length; i++) if (channels[i].autoName) q.push(i);
    var fails = 0; // API lỗi liên tiếp 3 lần thì dừng, đỡ gọi vô ích cả chục kênh
    (function step() {
      if (!q.length) return;
      if (playing) { setTimeout(step, 2000); return; }
      var i = q.shift();
      var ch = channels[i];
      fetchSources(ch.vtvgoId, function (err, data) {
        if (err) { if (++fails >= 3) return; } else { fails = 0; }
        if (!err && data && data.name) {
          ch.name = data.name;
          nameCache[ch.vtvgoId] = data.name;
          lsSet('vtv_names', JSON.stringify(nameCache));
          setLabel(i);
        }
        setTimeout(step, 150);
      });
    })();
  }

  // ---------- Phát ----------
  function showMsg(t, ms) {
    $('msg').textContent = t || '';
    clearTimeout(msgTimer);
    if (t && ms) msgTimer = setTimeout(function () { $('msg').textContent = ''; }, ms);
  }

  // Thanh nút khi đang xem: 0 Kênh trước, 1 Danh sách, 2 Kênh sau, 3 Trình phát, 4 Chất lượng
  var ctlBtns = [$('bPrev'), $('bList'), $('bNext'), $('bPlayer'), $('bQual')];
  var ctlFocus = -1;   // nút đang tô sáng khi điều khiển bằng remote (-1: chưa chọn nút nào, OK = về danh sách)

  function playerName() { return NATIVE ? 'ExoPlayer' : 'WebView'; }

  function updateCtlLabels() {
    $('bPlayer').textContent = 'Trình phát: ' + playerName();
    $('bQual').textContent = 'Chất lượng: ' + QNAME[qPref];
  }

  function paintCtl() {
    for (var i = 0; i < ctlBtns.length; i++) ctlBtns[i].className = (i === ctlFocus ? 'sel' : '');
  }

  function ctlVisible() { return $('ctl').style.display === 'block'; }

  function osdText() {
    return (playIdx + 1) + '. ' + channels[playIdx].name + '   ' + playerName() + (curRes ? ' ' + curRes : '') +
      '   (OK: về danh sách)';
  }

  // Cập nhật chữ trên OSD (vd khi biết độ phân giải) mà không làm nó hiện lại
  function refreshOsdText() {
    if (playing && playIdx >= 0 && $('osd').style.display === 'block') $('osd').textContent = osdText();
  }

  function showOsd() {
    var o = $('osd');
    o.textContent = osdText();
    o.style.display = 'block';
    clearTimeout(osdTimer);
    updateCtlLabels();
    paintCtl();
    $('ctl').style.display = 'block';
    osdTimer = setTimeout(hideOsd, ctlFocus >= 0 ? 6000 : 3500);
  }

  function hideOsd() {
    ctlFocus = -1;
    paintCtl();
    $('osd').style.display = 'none';
    $('ctl').style.display = 'none';
  }

  // Trái/phải trên remote: hiện thanh và di chuyển ô chọn giữa 5 nút (lần đầu rơi vào "Trình phát")
  function ctlMove(d) {
    if (!ctlVisible() || ctlFocus < 0) ctlFocus = 3;
    else ctlFocus = Math.max(0, Math.min(ctlBtns.length - 1, ctlFocus + d));
    showOsd();
  }

  function ctlActivate(i) {
    if (i === 0) zap(-1);
    else if (i === 1) stop();
    else if (i === 2) zap(1);
    else if (i === 3) togglePlayer();
    else cycleQuality();
    if (playing) showOsd();
  }

  function togglePlayer() {
    if (!NATIVE_OK) { showMsg('Máy này không dùng được ExoPlayer, chỉ có WebView', 3000); return; }
    plPref = plPref === 'exo' ? 'web' : 'exo';
    lsSet('vtv_pl', plPref);
    NATIVE = plPref === 'exo';
    curRes = '';
    updateCtlLabels();
    showMsg('Đổi sang ' + playerName() + '...', 0);
    restartCurrent();
  }

  function cycleQuality() {
    var n = (QUALS.indexOf(qPref) + 1) % QUALS.length;
    qPref = QUALS[n];
    lsSet('vtv_q', qPref);
    updateCtlLabels();
    if (!playing || playIdx < 0) return;
    if (NATIVE) {
      // ExoPlayer đổi luồng ngay, không phải tải lại kênh
      try { BRIDGE.setVideoQuality(qPref, 0); } catch (e) {}
      showMsg('Chất lượng: ' + QNAME[qPref], 2500);
    } else {
      showMsg('Chất lượng: ' + QNAME[qPref] + '...', 0);
      restartCurrent();
    }
  }

  // Phát lại link hiện tại (sau khi đổi trình phát hoặc chất lượng của WebView)
  function restartCurrent() {
    var ch = channels[playIdx];
    if (!playing || !ch) return;
    if (ch.sources && ch.sources.length) setVideoSrc(ch.sources[ch.srcIdx || 0]);
    else startChannel(playIdx, 0, false);
  }

  // ---------- Giới hạn chất lượng (HLS) ----------
  function resolveUrl(base, ref) {
    if (/^https?:\/\//i.test(ref)) return ref;
    var m = base.match(/^(https?:\/\/[^\/?#]+)([^?#]*)/i);
    if (!m) return ref;
    if (ref.charAt(0) === '/') return m[1] + ref;
    return m[1] + m[2].replace(/[^\/]*$/, '') + ref;
  }

  function pickVariant(text, base, maxH) {
    var lines = text.replace(/\r/g, '').split('\n');
    var vs = [];
    for (var i = 0; i < lines.length; i++) {
      var l = lines[i].trim();
      if (l.indexOf('#EXT-X-STREAM-INF') !== 0) continue;
      var bw = l.match(/BANDWIDTH=(\d+)/i);
      var rs = l.match(/RESOLUTION=(\d+)x(\d+)/i);
      var j = i + 1;
      while (j < lines.length && (!lines[j].trim() || lines[j].trim().charAt(0) === '#')) j++;
      if (j >= lines.length) break;
      vs.push({ uri: lines[j].trim(), bw: bw ? parseInt(bw[1], 10) : 0, h: rs ? parseInt(rs[2], 10) : 0 });
    }
    if (vs.length < 2) return null; // không phải danh sách nhiều chất lượng
    var cap = maxH * 3500; // ước lượng băng thông tối đa khi link không ghi độ phân giải
    var best = null, lowest = vs[0];
    for (var k = 0; k < vs.length; k++) {
      var v = vs[k];
      var ok = v.h ? (v.h <= maxH) : (v.bw && v.bw <= cap);
      var key = v.h || v.bw;
      var lowKey = lowest.h || lowest.bw;
      if (key < lowKey) lowest = v;
      if (ok && (!best || key > (best.h || best.bw))) best = v;
    }
    return resolveUrl(base, (best || lowest).uri);
  }

  var srcToken = 0;

  // Chiều cao tối đa khi phát bằng thẻ <video> của WebView (0 = không chọn luồng, để WebView tự quyết)
  function webCap() {
    if (qPref === 'best') return 99999;
    if (/^\d+$/.test(qPref)) return parseInt(qPref, 10);
    return 0;
  }

  function setVideoSrc(url) {
    var t = ++srcToken;
    var cap = NATIVE ? 0 : webCap();
    if (!cap) { applyVideoSrc(url); return; } // ExoPlayer tự chọn chất lượng theo lựa chọn của người dùng
    var x = new XMLHttpRequest();
    var done = false;
    function fin(u) { if (done) return; done = true; if (t === srcToken && playing) applyVideoSrc(u || url); }
    try {
      x.open('GET', url, true);
      x.timeout = 6000;
      x.ontimeout = function () { fin(null); };
      x.onerror = function () { fin(null); };
      x.onreadystatechange = function () {
        if (x.readyState !== 4) return;
        if (x.status !== 200) { fin(null); return; }
        var u = null;
        try { u = pickVariant(x.responseText || '', url, cap); } catch (e) { u = null; }
        fin(u);
      };
      x.send();
    } catch (e) { fin(null); }
  }

  function applyVideoSrc(url) {
    curSrc = url;
    curRes = '';
    if (NATIVE) {
      try {
        // tắt thẻ <video> (nếu trước đó đang phát bằng WebView) rồi giao cho ExoPlayer
        try { video.pause(); } catch (e) {}
        try { video.removeAttribute('src'); } catch (e) {}
        try { video.load(); } catch (e) {}
        setNativeLook(true);
        BRIDGE.playVideo(url, 0, qPref);
        return;
      } catch (e) { NATIVE_OK = false; NATIVE = false; setNativeLook(false); updateCtlLabels(); }
    } else if (NATIVE_OK) {
      // đang chuyển sang WebView: dừng ExoPlayer
      try { BRIDGE.stopVideo(); } catch (e) {}
    }
    setNativeLook(false);
    try { video.pause(); } catch (e) {}
    try { video.removeAttribute('src'); } catch (e) {}
    video.src = url;
    try { video.load(); } catch (e) {}
    try {
      var p = video.play();
      if (p && p.catch) p.catch(function () {});
    } catch (e) {}
  }

  // Lấy nguồn (nếu là link vtvgo) rồi phát. tryIdx: nguồn thứ mấy, refetched: đã lấy lại link chưa
  function startChannel(i, tryIdx, refetched) {
    var ch = channels[i];
    var token = ++playToken;
    if (!isOnline()) {
      // Chưa có mạng (hoặc DNS chưa dùng được): không ra lệnh API sớm, chờ rồi mới làm
      showMsg('Đang chờ kết nối mạng...', 0);
      setTimeout(function () {
        if (token === playToken && playing) startChannel(i, tryIdx, refetched);
      }, 1500);
      return;
    }
    showMsg(ch.vtvgoId ? 'Đang lấy luồng...' : 'Đang tải...', 0);

    function go(sources) {
      if (token !== playToken || !playing) return;
      ch.sources = sources;
      ch.srcIdx = tryIdx < sources.length ? tryIdx : 0;
      ch.refetched = refetched;
      setVideoSrc(sources[ch.srcIdx]);
    }

    if (!ch.vtvgoId) { go([ch.url]); return; }

    fetchSources(ch.vtvgoId, function (err, data) {
      if (token !== playToken || !playing) return;
      if (err) {
        ch.lastErr = err;
        showMsg(err + '. Bấm Back để quay lại, hoặc ▲▼ đổi kênh.', 0);
        return;
      }
      if (data.name && ch.autoName) {
        ch.name = data.name;
        nameCache[ch.vtvgoId] = data.name;
        lsSet('vtv_names', JSON.stringify(nameCache));
        setLabel(i);
        showOsd();
      }
      go(data.sources);
    });
  }

  function play(i) {
    if (i < 0 || i >= channels.length) return;
    playIdx = i;
    sel = i;
    playing = true;
    lastPlayAt = new Date().getTime();
    ctlFocus = -1;
    curRes = '';
    $('gridView').style.display = 'none';
    $('playerView').style.display = 'block';
    showOsd();
    startChannel(i, 0, false);
  }

  function stop() {
    playToken++;
    // Đổi giao diện trước, dọn video sau (và bọc try/catch) để lỗi của trình phát không chặn việc quay lại lưới
    playing = false;
    try { if (chPending) applyChannelUpdate(); } catch (e) {}
    $('playerView').style.display = 'none';
    $('gridView').style.display = 'block';
    hideOsd();
    showMsg('', 0);
    try { updateSel(); showSel(true); tick(); } catch (e) {}
    try { video.pause(); } catch (e) {}
    try { video.removeAttribute('src'); } catch (e) {}
    try { video.load(); } catch (e) {}
    if (NATIVE_OK) { try { BRIDGE.stopVideo(); } catch (e) {} }
    setNativeLook(false);
  }

  function zap(d) {
    if (!channels.length) return;
    play((playIdx + d + channels.length) % channels.length);
  }

  function onVideoPlaying() { showMsg('', 0); }
  function onVideoWaiting() { if (playing) showMsg('Đang đệm...', 0); }
  function onVideoError(detail) {
    if (!playing || playIdx < 0) return;
    var why = detail ? ' [' + detail + ']' : '';
    var ch = channels[playIdx];
    if (!ch.sources) return;
    // 1) link vtvgo: token có thể hết hạn -> xin link mới 1 lần
    if (ch.vtvgoId && !ch.refetched) {
      showMsg('Lỗi phát, đang lấy luồng mới...', 0);
      startChannel(playIdx, ch.srcIdx || 0, true);
      return;
    }
    // 2) thử nguồn dự phòng tiếp theo
    if (ch.srcIdx + 1 < ch.sources.length) {
      ch.srcIdx++;
      showMsg('Nguồn lỗi, đổi sang nguồn ' + (ch.srcIdx + 1) + '/' + ch.sources.length + '...' + why, 0);
      setVideoSrc(ch.sources[ch.srcIdx]);
      return;
    }
    showMsg('Không phát được kênh này' + why + '. Bấm Back để quay lại, ▲▼ để đổi kênh.', 0);
  }
  video.addEventListener('playing', onVideoPlaying);
  video.addEventListener('waiting', onVideoWaiting);
  video.addEventListener('error', function () { if (!NATIVE) onVideoError(''); });
  function onWebSize() {
    if (NATIVE || !playing || !video.videoWidth) return;
    curRes = video.videoWidth + 'x' + video.videoHeight;
    refreshOsdText();
  }
  video.addEventListener('loadedmetadata', onWebSize);
  video.addEventListener('resize', onWebSize);

  // Sự kiện từ ExoPlayer (Java gọi sang)
  window.nativeVideo = function (type, detail) {
    if (!playing || !NATIVE) return;
    if (type === 'playing') onVideoPlaying();
    else if (type === 'waiting') onVideoWaiting();
    else if (type === 'size') { curRes = detail || ''; refreshOsdText(); }
    else if (type === 'error') onVideoError(detail);
    else if (type === 'fatal') {
      // ExoPlayer không khởi tạo được: quay về thẻ <video> và phát lại link hiện tại
      NATIVE_OK = false;
      NATIVE = false;
      setNativeLook(false);
      updateCtlLabels();
      if (curSrc) applyVideoSrc(curSrc);
    }
  };

  // Tô sáng kênh đang chọn (chỉ đổi ô cũ và ô mới)
  function updateSel() {
    if (tileEls[shownSel]) tileEls[shownSel].el.className = 'tl ch';
    if (tileEls[sel]) tileEls[sel].el.className = 'tl ch sel';
    shownSel = sel;
  }

  // ---------- Đồng hồ ----------
  // ---------- Âm lịch Việt Nam (thuật toán Hồ Ngọc Đức, múi giờ UTC+7) ----------
  var CAN = ['Giáp', 'Ất', 'Bính', 'Đinh', 'Mậu', 'Kỷ', 'Canh', 'Tân', 'Nhâm', 'Quý'];
  var CHI = ['Tý', 'Sửu', 'Dần', 'Mão', 'Thìn', 'Tỵ', 'Ngọ', 'Mùi', 'Thân', 'Dậu', 'Tuất', 'Hợi'];
  var PI = Math.PI;

  function jdFromDate(dd, mm, yy) {
    var a = Math.floor((14 - mm) / 12);
    var y = yy + 4800 - a;
    var m = mm + 12 * a - 3;
    var jd = dd + Math.floor((153 * m + 2) / 5) + 365 * y + Math.floor(y / 4) - Math.floor(y / 100) + Math.floor(y / 400) - 32045;
    if (jd < 2299161) jd = dd + Math.floor((153 * m + 2) / 5) + 365 * y + Math.floor(y / 4) - 32083;
    return jd;
  }
  function newMoon(k) {
    var T = k / 1236.85, T2 = T * T, T3 = T2 * T, dr = PI / 180;
    var Jd1 = 2415020.75933 + 29.53058868 * k + 0.0001178 * T2 - 0.000000155 * T3;
    Jd1 = Jd1 + 0.00033 * Math.sin((166.56 + 132.87 * T - 0.009173 * T2) * dr);
    var M = 359.2242 + 29.10535608 * k - 0.0000333 * T2 - 0.00000347 * T3;
    var Mpr = 306.0253 + 385.81691806 * k + 0.0107306 * T2 + 0.00001236 * T3;
    var F = 21.2964 + 390.67050646 * k - 0.0016528 * T2 - 0.00000239 * T3;
    var C1 = (0.1734 - 0.000393 * T) * Math.sin(M * dr) + 0.0021 * Math.sin(2 * dr * M);
    C1 = C1 - 0.4068 * Math.sin(Mpr * dr) + 0.0161 * Math.sin(dr * 2 * Mpr);
    C1 = C1 - 0.0004 * Math.sin(dr * 3 * Mpr);
    C1 = C1 + 0.0104 * Math.sin(dr * 2 * F) - 0.0051 * Math.sin(dr * (M + Mpr));
    C1 = C1 - 0.0074 * Math.sin(dr * (M - Mpr)) + 0.0004 * Math.sin(dr * (2 * F + M));
    C1 = C1 - 0.0004 * Math.sin(dr * (2 * F - M)) - 0.0006 * Math.sin(dr * (2 * F + Mpr));
    C1 = C1 + 0.0010 * Math.sin(dr * (2 * F - Mpr)) + 0.0005 * Math.sin(dr * (2 * Mpr + M));
    var deltat;
    if (T < -11) deltat = 0.001 + 0.000839 * T + 0.0002261 * T2 - 0.00000845 * T3 - 0.000000081 * T * T3;
    else deltat = -0.000278 + 0.000265 * T + 0.000262 * T2;
    return Jd1 + C1 - deltat;
  }
  function sunLongitude(jdn) {
    var T = (jdn - 2451545.0) / 36525, T2 = T * T, dr = PI / 180;
    var M = 357.52910 + 35999.05030 * T - 0.0001559 * T2 - 0.00000048 * T * T2;
    var L0 = 280.46645 + 36000.76983 * T + 0.0003032 * T2;
    var DL = (1.914600 - 0.004817 * T - 0.000014 * T2) * Math.sin(dr * M);
    DL = DL + (0.019993 - 0.000101 * T) * Math.sin(dr * 2 * M) + 0.000290 * Math.sin(dr * 3 * M);
    var L = (L0 + DL) * dr;
    L = L - PI * 2 * Math.floor(L / (PI * 2));
    return L;
  }
  function sunLongitudeIdx(dayNumber, tz) { return Math.floor(sunLongitude(dayNumber - 0.5 - tz / 24) / PI * 6); }
  function newMoonDay(k, tz) { return Math.floor(newMoon(k) + 0.5 + tz / 24); }
  function lunarMonth11(yy, tz) {
    var off = jdFromDate(31, 12, yy) - 2415021;
    var k = Math.floor(off / 29.530588853);
    var nm = newMoonDay(k, tz);
    if (sunLongitudeIdx(nm, tz) >= 9) nm = newMoonDay(k - 1, tz);
    return nm;
  }
  function leapMonthOffset(a11, tz) {
    var k = Math.floor((a11 - 2415021.076998695) / 29.530588853 + 0.5);
    var last = 0, i = 1;
    var arc = sunLongitudeIdx(newMoonDay(k + i, tz), tz);
    do {
      last = arc;
      i++;
      arc = sunLongitudeIdx(newMoonDay(k + i, tz), tz);
    } while (arc !== last && i < 14);
    return i - 1;
  }
  // -> {day, month, year, leap, jd}
  function solarToLunar(dd, mm, yy, tz) {
    var dayNumber = jdFromDate(dd, mm, yy);
    var k = Math.floor((dayNumber - 2415021.076998695) / 29.530588853);
    var monthStart = newMoonDay(k + 1, tz);
    if (monthStart > dayNumber) monthStart = newMoonDay(k, tz);
    var a11 = lunarMonth11(yy, tz);
    var b11 = a11;
    var lunarYear;
    if (a11 >= monthStart) { lunarYear = yy; a11 = lunarMonth11(yy - 1, tz); }
    else { lunarYear = yy + 1; b11 = lunarMonth11(yy + 1, tz); }
    var lunarDay = dayNumber - monthStart + 1;
    var diff = Math.floor((monthStart - a11) / 29);
    var lunarLeap = false;
    var lunarMonth = diff + 11;
    if (b11 - a11 > 365) {
      var leapOff = leapMonthOffset(a11, tz);
      if (diff >= leapOff) {
        lunarMonth = diff + 10;
        if (diff === leapOff) lunarLeap = true;
      }
    }
    if (lunarMonth > 12) lunarMonth -= 12;
    if (lunarMonth >= 11 && diff < 4) lunarYear -= 1;
    return { day: lunarDay, month: lunarMonth, year: lunarYear, leap: lunarLeap, jd: dayNumber };
  }
  // Dòng chữ âm lịch
  function lunarLine(d) {
    var L = solarToLunar(d.getDate(), d.getMonth() + 1, d.getFullYear(), 7);
    var ngay = CAN[(L.jd + 9) % 10] + ' ' + CHI[(L.jd + 1) % 12];
    var thang = CAN[(L.year * 12 + L.month + 3) % 10] + ' ' + CHI[(L.month + 1) % 12];
    var nam = CAN[(L.year + 6) % 10] + ' ' + CHI[(L.year + 8) % 12];
    return 'Âm lịch: ' + L.day + '/' + L.month + (L.leap ? ' nhuận' : '') + ' - ngày ' + ngay +
      ', tháng ' + thang + ', năm ' + nam;
  }

  var lastTime = '', lastDate = '';
  function pad(n) { return n < 10 ? '0' + n : '' + n; }
  function tick() {
    var d = new Date();
    var t = pad(d.getHours()) + ':' + pad(d.getMinutes());
    var dt = pad(d.getDate()) + '/' + pad(d.getMonth() + 1) + '/' + d.getFullYear();
    if (t !== lastTime) { lastTime = t; $('time').textContent = t; }
    if (dt !== lastDate) {
      lastDate = dt;
      $('date').textContent = 'Dương lịch: ' + dt;
      try { $('lunar').textContent = lunarLine(d); } catch (e) { $('lunar').textContent = ''; }
    }
  }
  setInterval(function () { if (!playing) tick(); }, 1000);

  // ---------- Hình nền (ảnh ngẫu nhiên trong thư mục dữ liệu của app) ----------
  var wallStamp = null;
  function refreshWall() {
    var st = '';
    try { st = BRIDGE.getBackgroundStamp() || ''; } catch (e) { st = ''; }
    if (st === wallStamp) return;
    wallStamp = st;
    var wall = $('wall');
    var uri = '';
    if (st) {
      try { uri = BRIDGE.getBackground() || ''; } catch (e) { uri = ''; }
    }
    if (uri && (uri.indexOf('file:') === 0 || uri.indexOf('data:image/') === 0)) {
      // Nạp thử ảnh trước: được thì mới đặt làm nền, lỗi thì giữ hình nền mặc định
      var im = new Image();
      im.onload = function () { wall.style.backgroundImage = 'url("' + uri + '")'; };
      im.onerror = function () { wall.style.backgroundImage = ''; };
      im.src = uri;
    } else {
      wall.style.backgroundImage = ''; // về hình nền mặc định trong style.css
    }
  }

  // ---------- Phím điều khiển ----------
  var lastBackAt = 0;
  var numBuf = '';
  var numTimer = null;
  var numOsd = $('numOsd');

  function now() { return new Date().getTime(); }
  function isBack(k) { return k === 461 || k === 8 || k === 27 || k === 10009; }

  function showNum(text, ms) {
    numOsd.textContent = text;
    numOsd.style.display = text ? 'block' : 'none';
    clearTimeout(numTimer);
    if (text && ms) numTimer = setTimeout(function () { numOsd.style.display = 'none'; }, ms);
  }

  function commitNum() {
    clearTimeout(numTimer);
    var n = parseInt(numBuf, 10);
    numBuf = '';
    if (n >= 1 && n <= channels.length) {
      showNum('', 0);
      play(n - 1);
    } else {
      showNum('Không có kênh ' + n, 1800);
    }
  }

  function numKey(d) {
    if (!channels.length) return;
    if (numBuf.length >= 3) numBuf = '';
    numBuf += d;
    var n = parseInt(numBuf, 10);
    if (n === 0) { numBuf = ''; return; }
    showNum('Kênh ' + numBuf + '_', 0);
    clearTimeout(numTimer);
    // đủ chữ số (không thể có số lớn hơn) thì chuyển ngay, nếu không thì chờ thêm
    if (n * 10 > channels.length || numBuf.length >= 3) commitNum();
    else numTimer = setTimeout(commitNum, 1200);
  }

  function goBack() {
    lastBackAt = now();
    if (playing) { stop(); return; }
    try { BRIDGE.exit(); } catch (e) { window.close(); }
  }

  function onKeyDown(e) {
    var k = e.keyCode;
    var digit = (k >= 48 && k <= 57) ? k - 48 : ((k >= 96 && k <= 105) ? k - 96 : -1);
    if (digit >= 0) { numKey(digit); e.preventDefault(); return; }
    if (isBack(k)) {
      // vừa quay về lưới từ player (giữ phím/lặp phím) thì không thoát app
      if (!playing && now() - lastBackAt < 800) { e.preventDefault(); return; }
      goBack();
      e.preventDefault();
      return;
    }
    if (k === 13 && numBuf) { commitNum(); e.preventDefault(); return; }
    if (playing) {
      if (k === 38 || k === 33 || k === 427) { zap(1); e.preventDefault(); }
      else if (k === 40 || k === 34 || k === 428) { zap(-1); e.preventDefault(); }
      else if (k === 13) {
        // OK: đang chọn một nút trên thanh tùy chọn thì bấm nút đó; không thì quay về lưới
        // (bỏ qua nếu vừa mới bấm chọn kênh, tránh lặp phím)
        if (ctlFocus >= 0 && ctlVisible()) { if (!e.repeat) ctlActivate(ctlFocus); }
        else if (now() - lastPlayAt > 600) stop();
        e.preventDefault();
      }
      else if (k === 37 || k === 39) { ctlMove(k === 39 ? 1 : -1); e.preventDefault(); }
      else if (k !== 173 && k !== 174 && k !== 175) { showOsd(); e.preventDefault(); } // phím bất kỳ (trừ âm lượng): hiện tùy chọn
      return;
    }
    // Lưới kênh
    if (k === 37) { if (sel % COLS > 0) sel--; }
    else if (k === 39) { if (sel % COLS < COLS - 1 && sel + 1 < channels.length) sel++; }
    else if (k === 38) { if (sel >= COLS) sel -= COLS; }
    else if (k === 40) {
      if (Math.floor(sel / COLS) < Math.floor((channels.length - 1) / COLS)) sel = Math.min(sel + COLS, channels.length - 1);
    }
    else if (k === 13) { if (!e.repeat) play(sel); }
    else return;
    updateSel();
    showSel(false);
    e.preventDefault();
  }

  // Một số bản webOS chỉ gửi phím Back ở sự kiện keyup: dự phòng cho trường hợp đó (khi đang xem)
  function onKeyUp(e) {
    if (isBack(e.keyCode) && playing && now() - lastBackAt > 800) {
      goBack();
      e.preventDefault();
    }
  }

  var pStartX = 0, pStartY = 0;
  var playerEl = $('playerView');

  playerEl.addEventListener('touchstart', function (e) {
    if (!e.touches.length) return;
    pStartX = e.touches[0].clientX;
    pStartY = e.touches[0].clientY;
  }, false);

  playerEl.addEventListener('touchend', function (e) {
    if (!playing || !e.changedTouches.length) return;
    var t = e.target;
    if (t && t.tagName === 'BUTTON') return; // để nút tự xử lý click
    e.preventDefault();
    var dx = e.changedTouches[0].clientX - pStartX;
    var dy = e.changedTouches[0].clientY - pStartY;
    if (Math.abs(dy) > 80 && Math.abs(dy) > Math.abs(dx)) {
      zap(dy < 0 ? 1 : -1); // vuốt lên = kênh sau, vuốt xuống = kênh trước
    } else if ($('ctl').style.display === 'block') {
      hideOsd();
    } else {
      showOsd();
    }
  }, false);

  $('bPrev').addEventListener('click', function () { if (playing) zap(-1); }, false);
  $('bNext').addEventListener('click', function () { if (playing) zap(1); }, false);
  $('bList').addEventListener('click', function () { if (playing) stop(); }, false);
  // Chạm vào nút: bấm xong nút vẫn hiện thêm vài giây (ctlActivate gọi showOsd) và bỏ ô chọn của remote
  $('bPlayer').addEventListener('click', function () { if (playing) { ctlFocus = -1; ctlActivate(3); } }, false);
  $('bQual').addEventListener('click', function () { if (playing) { ctlFocus = -1; ctlActivate(4); } }, false);

  window.nativeBack = function () {
    if (!playing && now() - lastBackAt < 800) return;
    goBack();
  };
  // Phím điều hướng do Java chuyển vào (down: true = nhấn, false = nhả)
  window.nativeKey = function (down, k, rep) {
    var ev = { keyCode: k, repeat: !!rep, preventDefault: function () {} };
    if (down) onKeyDown(ev); else onKeyUp(ev);
  };
  window.nativeZap = function (d) { if (playing) zap(d); };
  // Phím bất kỳ khác (màu, Info, Menu, Play...; Java đã loại âm lượng/nguồn): đang xem thì hiện thanh tùy chọn
  window.nativeAnyKey = function () { if (playing && !numBuf) showOsd(); };
  // Quay lại app từ nền: cập nhật hình nền, đồng hồ; phát tiếp nếu đang dùng WebView
  window.nativeRefresh = function () {
    refreshWall();
    tick();
    if (playing && !NATIVE) { try { var p = video.play(); if (p && p.catch) p.catch(function () {}); } catch (e) {} }
  };
  window.nativePause = function () { if (playing && !NATIVE) { try { video.pause(); } catch (e) {} } };

  window.addEventListener('keydown', onKeyDown, true);
  window.addEventListener('keyup', onKeyUp, true);

  // ---------- Danh sách kênh mới tải từ Google Drive (Java gọi khi file trong app vừa được ghi đè) ----------
  function applyChannelUpdate() {
    chPending = false;
    var t = '';
    try { t = BRIDGE.readChannels() || ''; } catch (e) { t = ''; }
    if (!t || t === lastText) return;
    var list = parse(t);
    if (!list.length) return;
    var selUrl = channels[sel] ? channels[sel].url : null;
    lastText = t;
    channels = list;
    sel = 0;
    if (selUrl) for (var i = 0; i < list.length; i++) if (list[i].url === selUrl) { sel = i; break; }
    render();
    whenOnline(resolveNames);
  }
  // Đang xem kênh thì để yên (đổi danh sách giữa chừng làm lệch số kênh); áp dụng khi quay lại lưới
  window.onChannelsUpdated = function () {
    if (playing) { chPending = true; return; }
    applyChannelUpdate();
  };

  // ---------- Khởi động ----------
  tick();
  setTimeout(refreshWall, 600);   // hình nền nạp sau, để lưới kênh hiện trước
  loadChannels(function (list, why) {
    channels = list;
    if (!list.length) {
      chanRow.innerHTML = '<div class="err">Không đọc được danh sách kênh.<br>' +
        channelPath() + '<br>' + (why || '') + '</div>';
      return;
    }
    render();
    setTimeout(function () { whenOnline(resolveNames); }, 3000);   // chờ có mạng mới đi lấy tên kênh
  });
})();
