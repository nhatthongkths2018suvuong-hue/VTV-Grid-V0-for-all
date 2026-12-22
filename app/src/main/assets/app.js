(function () {
  'use strict';

  // Android: file nằm ở thư mục riêng của app, đường dẫn do phần Java cung cấp
  var BRIDGE = window.AndroidBridge || null;
  function channelPath() { try { return BRIDGE.getPath(); } catch (e) { return ''; } }
  var API = 'https://api.vtvdigital.org/live-channel/v21.0/playback/source';
  var COLS = 4;
  var CELL_H = 130;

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
  var gridEl = $('grid');
  var video = $('video');
  // Phát bằng ExoPlayer (Java) nếu có; không có (hoặc khởi tạo lỗi) thì dùng thẻ <video> của WebView
  var NATIVE_OK = false;   // máy có ExoPlayer dùng được
  try { NATIVE_OK = !!(BRIDGE.hasNativePlayer && BRIDGE.hasNativePlayer()); } catch (e) { NATIVE_OK = false; }
  // Lựa chọn của người dùng (nhớ lại cho lần sau, dùng chung cho mọi kênh):
  // trình phát 'exo' | 'web', chất lượng 'auto' | 'best' | '1080' | '720' | '480' | '360'
  var QUALS = ['auto', 'best', '1080', '720', '480', '360'];
  var QNAME = { auto: 'Tự động', best: 'Cao nhất', '1080': '1080p', '720': '720p', '480': '480p', '360': '360p' };
  var plPref = lsGet('vtv_pl') === 'web' ? 'web' : 'exo';
  var qPref = lsGet('vtv_q') || 'auto';
  if (!QNAME[qPref]) qPref = 'auto';
  var NATIVE = NATIVE_OK && plPref === 'exo';   // true = đang phát bằng ExoPlayer
  var curRes = '';           // độ phân giải đang phát (vd 1920x1080), để hiện trên OSD
  var ctlFocus = -1;         // nút đang tô sáng trên thanh tùy chọn khi dùng remote (-1: chưa chọn nút nào)
  var ctlBtns = [$('bPrev'), $('bList'), $('bNext'), $('bPlayer'), $('bQual')];
  var curSrc = '';
  var curNote = '';          // cảnh báo từ ExoPlayer (vd máy không giải mã được âm thanh của kênh)
  var retryTimer = null;     // hẹn giờ tự kết nối lại
  function clearRetry() { if (retryTimer) { clearTimeout(retryTimer); retryTimer = null; } }
  function setNativeLook(on) { document.documentElement.className = on ? 'nv' : ''; }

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
  // Các kiểu link bộ phát hỗ trợ: http(s) (HLS, DASH, TS, MP4, MKV, FLV, MP3...), rtmp, rtsp, udp (multicast)
  var RE_SCHEME = /(https?|rtmp|rtsp|udp):\/\//i;
  var MAX_RETRY = 3;         // số lần tự kết nối lại khi mất luồng

  function cleanName(s) {
    s = (s || '').replace(/[\[\]\(\)]/g, ' ').replace(/[|,;:=\-–—]+\s*$/, '').replace(/^\s*[|,;:\-–—]+/, '').trim();
    if (/vtv\s*go|vtvgo|trực tiếp/i.test(s)) return null; // tiêu đề trang, không phải tên kênh
    return s || null;
  }

  // Tên tiêu đề HTTP về dạng chuẩn (nhiều danh sách ghi theo kiểu VLC / Kodi / TiviMate)
  function canonHeader(k) {
    var l = String(k).toLowerCase();
    if (l === 'user-agent' || l === 'useragent' || l === 'http-user-agent') return 'User-Agent';
    if (l === 'referer' || l === 'referrer' || l === 'http-referrer' || l === 'http-referer') return 'Referer';
    if (l === 'origin' || l === 'http-origin') return 'Origin';
    if (l === 'cookie' || l === 'http-cookie') return 'Cookie';
    return String(k);
  }
  function isKnownHeader(k) {
    var c = canonHeader(k);
    return c === 'User-Agent' || c === 'Referer' || c === 'Origin' || c === 'Cookie';
  }
  function hasKeys(o) {
    for (var k in o) if (Object.prototype.hasOwnProperty.call(o, k)) return true;
    return false;
  }
  function decodeVal(v) {
    try { return decodeURIComponent(v.replace(/\+/g, '%2B')); } catch (e) { return v; }
  }
  // "User-Agent=abc&Referer=https://x" (kiểu Kodi / TiviMate); dấu | cũng được coi như dấu &
  function parseHeaderPairs(str, into) {
    var parts = String(str).replace(/\|/g, '&').split('&');
    for (var i = 0; i < parts.length; i++) {
      var p = parts[i];
      var e = p.indexOf('=');
      if (e <= 0) continue;
      var k = p.substring(0, e).trim();
      var v = decodeVal(p.substring(e + 1).trim());
      if (k && v) into[canonHeader(k)] = v;
    }
  }

  // Hỗ trợ: M3U chuẩn (#EXTINF, #EXTVLCOPT, #EXTHTTP, #KODIPROP), hoặc từng dòng "Tên|link" / "Tên,link" / chỉ link,
  // link có thể kèm tiêu đề HTTP: link|User-Agent=...&Referer=...
  function parse(text) {
    var out = [];
    var lines = text.replace(/\r/g, '').split('\n');
    var pendingName = null;
    var pendHdr = {}, pendDrmType = null, pendDrmKey = null;
    for (var i = 0; i < lines.length; i++) {
      var l = lines[i].replace(/^\uFEFF/, '').trim();
      if (!l || l.charAt(0) === ';') continue;
      var up = l.toUpperCase();
      if (up.indexOf('#EXTINF') === 0) {
        var c = l.lastIndexOf(',');
        pendingName = c >= 0 ? cleanName(l.substring(c + 1)) : null;
        continue;
      }
      if (up.indexOf('#EXTVLCOPT:') === 0) {
        var vo = l.substring(11), ve = vo.indexOf('=');
        if (ve > 0) {
          var vk = vo.substring(0, ve).trim(), vv = vo.substring(ve + 1).trim();
          if (vv && isKnownHeader(vk)) pendHdr[canonHeader(vk)] = vv;
        }
        continue;
      }
      if (up.indexOf('#EXTHTTP:') === 0) {
        try {
          var hj = JSON.parse(l.substring(9));
          for (var hk in hj) {
            if (Object.prototype.hasOwnProperty.call(hj, hk) && hj[hk]) pendHdr[canonHeader(hk)] = String(hj[hk]);
          }
        } catch (e) {}
        continue;
      }
      if (up.indexOf('#KODIPROP:') === 0) {
        var kp = l.substring(10), ke = kp.indexOf('=');
        if (ke > 0) {
          var kk = kp.substring(0, ke).trim().toLowerCase(), kv = kp.substring(ke + 1).trim();
          if (/license_type$/.test(kk)) pendDrmType = kv;
          else if (/license_key$/.test(kk)) pendDrmKey = kv;
          else if (/drm_legacy$/.test(kk)) {
            var bar0 = kv.indexOf('|');
            if (bar0 > 0) { pendDrmType = kv.substring(0, bar0); pendDrmKey = kv.substring(bar0 + 1); }
          } else if (/(stream|manifest)_headers$/.test(kk)) parseHeaderPairs(kv, pendHdr);
        }
        continue;
      }
      if (l.charAt(0) === '#' || l.indexOf('//') === 0) continue;
      var m = l.match(RE_SCHEME);
      if (!m) continue;
      var rest = l.substring(m.index);
      var bar = rest.indexOf('|');
      var base = bar > 0 ? rest.substring(0, bar) : rest;
      var url = base.replace(/\s.*$/, '').replace(/[)\]"']+$/, '');   // bỏ phần thừa sau khoảng trắng / dấu đóng ngoặc
      if (url.length <= m[0].length) continue;
      var name = cleanName(l.substring(0, m.index)) || pendingName;
      var hdr = {};
      for (var pk in pendHdr) if (Object.prototype.hasOwnProperty.call(pendHdr, pk)) hdr[pk] = pendHdr[pk];
      if (bar > 0) parseHeaderPairs(rest.substring(bar + 1), hdr);
      var g = url.match(RE_VTVGO);
      var ch = { name: name, url: url, vtvgoId: g ? g[1] : null };
      if (hasKeys(hdr)) ch.headers = hdr;
      if (pendDrmKey) { ch.drmType = pendDrmType || ''; ch.drmKey = pendDrmKey; }
      pendingName = null;
      pendHdr = {};
      pendDrmType = null;
      pendDrmKey = null;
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

  // ---------- Lưới ----------
  var inner = document.createElement('div');
  inner.id = 'gridInner';
  gridEl.appendChild(inner);
  var cellSpans = [];

  function label(i) { return (i + 1) + '. ' + channels[i].name; }
  function setLabel(i) { if (cellSpans[i]) cellSpans[i].textContent = label(i); }

  var cellEls = [];
  var shownSel = -1;
  var shownTop = null;

  function render() {
    inner.innerHTML = '';
    cellSpans = [];
    cellEls = [];
    shownSel = -1;
    shownTop = null;
    var frag = document.createDocumentFragment();
    for (var i = 0; i < channels.length; i++) {
      var d = document.createElement('div');
      d.className = 'cell';
      var s = document.createElement('span');
      s.textContent = label(i);
      d.appendChild(s);
      frag.appendChild(d);
      cellSpans.push(s);
      cellEls.push(d);
    }
    inner.appendChild(frag);
    scrollToSel();
  }

  // Chỉ cập nhật ô cũ/mới và chỉ cuộn khi hàng đầu thay đổi
  function scrollToSel() {
    if (shownSel !== sel) {
      if (cellEls[shownSel]) cellEls[shownSel].className = 'cell';
      if (cellEls[sel]) cellEls[sel].className = 'cell sel';
      shownSel = sel;
    }
    var row = Math.floor(sel / COLS);
    var firstRow = Math.max(0, row - 3);
    var top = 20 - firstRow * CELL_H;
    if (top !== shownTop) {
      inner.style.top = top + 'px';
      shownTop = top;
    }
  }

  // ---------- Cảm ứng ----------
  function cellIndexOf(el) {
    while (el && el !== inner) {
      if (el.className && String(el.className).indexOf('cell') === 0) return cellEls.indexOf(el);
      el = el.parentNode;
    }
    return -1;
  }

  function minInnerTop() {
    var rows = Math.ceil(channels.length / COLS);
    return Math.min(20, 540 - rows * CELL_H);
  }

  var tStartY = 0, tStartTop = 0, tMoved = false, tTarget = null;

  gridEl.addEventListener('touchstart', function (e) {
    if (playing || !e.touches.length) return;
    tStartY = e.touches[0].clientY;
    tStartTop = (shownTop === null) ? 20 : shownTop;
    tMoved = false;
    tTarget = e.target;
  }, false);

  gridEl.addEventListener('touchmove', function (e) {
    if (playing || !e.touches.length) return;
    var dy = e.touches[0].clientY - tStartY;
    if (!tMoved && Math.abs(dy) < 12) return;
    tMoved = true;
    var top = Math.max(minInnerTop(), Math.min(20, tStartTop + dy));
    inner.style.top = top + 'px';
    shownTop = top;
    e.preventDefault();
  }, false);

  gridEl.addEventListener('touchend', function (e) {
    if (playing) return;
    e.preventDefault(); // chặn "click" ảo sinh ra sau khi chạm
    if (tMoved) return;
    var i = cellIndexOf(tTarget);
    if (i >= 0) play(i);
  }, false);

  function move(d) {
    if (!channels.length) return;
    var n = sel + d;
    if (n < 0 || n >= channels.length) return;
    sel = n;
    scrollToSel();
  }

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
      '   (OK: về danh sách)' + (curNote ? '   [!] ' + curNote : '');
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

  // Tùy chọn riêng của kênh gửi sang Java (JSON): số lần đã thử lại, tiêu đề HTTP, khóa DRM
  function optsJson(ch) {
    var o = { a: (ch && ch.retry) || 0 };
    if (ch && ch.headers) o.h = ch.headers;
    if (ch && ch.drmKey) { o.dt = ch.drmType || ''; o.dk = ch.drmKey; }
    try { return JSON.stringify(o); } catch (e) { return ''; }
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
        if (typeof BRIDGE.playVideoEx === 'function') BRIDGE.playVideoEx(url, 0, qPref, optsJson(channels[playIdx]));
        else BRIDGE.playVideo(url, 0, qPref);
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
    curNote = '';
    clearRetry();
    channels[i].retry = 0;
    $('gridView').style.display = 'none';
    $('playerView').style.display = 'block';
    showOsd();
    startChannel(i, 0, false);
  }

  function stop() {
    playToken++;
    clearRetry();
    // Đổi giao diện trước, dọn video sau (và bọc try/catch) để lỗi của trình phát không chặn việc quay lại lưới
    playing = false;
    try { if (chPending) applyChannelUpdate(); } catch (e) {}
    $('playerView').style.display = 'none';
    $('gridView').style.display = 'block';
    hideOsd();
    showMsg('', 0);
    try { scrollToSel(); } catch (e) {}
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

  function onVideoPlaying() {
    showMsg('', 0);
    if (playIdx >= 0 && channels[playIdx]) channels[playIdx].retry = 0;   // lên hình được: đặt lại bộ đếm thử lại
  }
  function onVideoWaiting() { if (playing) showMsg('Đang đệm...', 0); }
  // dead = true: lỗi chắc chắn không khá hơn nếu thử lại (link chết, định dạng/DRM không hỗ trợ)
  function onVideoError(detail, dead) {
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
    // 3) mất mạng / luồng bị ngắt: tự kết nối lại tối đa MAX_RETRY lần, cách nhau vài giây.
    //    Từ lần thứ 2 Java dò kỹ link và đổi kiểu User-Agent (một số máy chủ chỉ trả luồng cho trình phát)
    if (!dead && (ch.retry || 0) < MAX_RETRY) {
      ch.retry = (ch.retry || 0) + 1;
      showMsg('Mất kết nối, thử lại (' + ch.retry + '/' + MAX_RETRY + ')...' + why, 0);
      clearRetry();
      var idx = playIdx;
      retryTimer = setTimeout(function () {
        retryTimer = null;
        if (!playing || playIdx !== idx) return;
        if (ch.vtvgoId) startChannel(idx, 0, true);
        else { ch.srcIdx = 0; setVideoSrc(ch.sources[0]); }
      }, 2500);
      return;
    }
    showMsg('Không phát được kênh này' + why + '. Bấm Back để quay lại, ▲▼ để đổi kênh.', 0);
  }
  video.addEventListener('playing', onVideoPlaying);
  video.addEventListener('waiting', onVideoWaiting);
  video.addEventListener('error', function () {
    if (NATIVE) return;
    // hiện mã lỗi của thẻ <video> để biết vì sao WebView không phát được (1..4)
    onVideoError('WebView mã ' + (video.error ? video.error.code : '?'), false);
  });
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
    else if (type === 'error') onVideoError(detail, false);
    else if (type === 'dead') onVideoError(detail, true);
    else if (type === 'note') { curNote = detail || ''; showOsd(); }
    else if (type === 'fatal') {
      // ExoPlayer không khởi tạo được: quay về thẻ <video> và phát lại link hiện tại
      NATIVE_OK = false;
      NATIVE = false;
      setNativeLook(false);
      updateCtlLabels();
      if (curSrc) applyVideoSrc(curSrc);
    }
  };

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
    if (k === 37) move(-1);
    else if (k === 39) move(1);
    else if (k === 38) move(-COLS);
    else if (k === 40) move(COLS);
    else if (k === 13) play(sel);
    else return;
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
  // Chạm vào nút: bấm xong thanh vẫn hiện thêm vài giây (ctlActivate gọi showOsd) và bỏ ô chọn của remote
  $('bPlayer').addEventListener('click', function () { if (playing) { ctlFocus = -1; ctlActivate(3); } }, false);
  $('bQual').addEventListener('click', function () { if (playing) { ctlFocus = -1; ctlActivate(4); } }, false);

  window.nativeBack = function () {
    if (!playing && now() - lastBackAt < 800) return;
    goBack();
  };
  window.nativeZap = function (d) { if (playing) zap(d); };
  // Phím bất kỳ khác (màu, Info, Menu, Play...; Java đã loại âm lượng/nguồn): đang xem thì hiện thanh tùy chọn
  window.nativeAnyKey = function () { if (playing && !numBuf) showOsd(); };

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
    resolveNames();
  }
  // Đang xem kênh thì để yên (đổi danh sách giữa chừng làm lệch số kênh); áp dụng khi quay lại lưới
  window.onChannelsUpdated = function () {
    if (playing) { chPending = true; return; }
    applyChannelUpdate();
  };

  // ---------- Khởi động ----------
  loadChannels(function (list, why) {
    channels = list;
    if (!list.length) {
      inner.innerHTML = '<div style="font-size:24px;padding:30px;line-height:1.5">Không đọc được danh sách kênh.<br><br>' +
        channelPath() + '<br>' + (why || '') + '</div>';
      return;
    }
    render();
    resolveNames();
  });
})();
