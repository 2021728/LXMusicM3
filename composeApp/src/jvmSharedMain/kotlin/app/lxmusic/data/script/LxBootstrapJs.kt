package app.lxmusic.data.script

/**
 * 注入到 QuickJS 沙箱的兼容层源码。
 *
 * 安全边界：
 *  - 宿主绑定只在 IIFE 开头被捕获为闭包局部变量，随后从 globalThis 删除/清空；
 *  - 脚本只能拿到 lx 门面（request/on/send/utils/currentScriptInfo/...），看不到文件系统、网络客户端、Cookie 或宿主对象；
 *  - 所有 HTTP 只能经 lx.request -> __lxHostRequestStart -> 宿主 __lxRequest 代发，并由宿主按 sourceKey 限流。
 *
 * 兼容基线：洛雪官方自定义源 API（EVENT_NAMES / on / send / request / utils / env / version / currentScriptInfo），
 * 以及社区脚本常用的 console / setTimeout / setInterval / Buffer / atob / btoa / TextEncoder / TextDecoder / URLSearchParams。
 */
object LxBootstrapJs {
    val SOURCE: String = """
(function () {
  'use strict';

  // ---- 捕获宿主绑定到闭包局部变量，之后会从 globalThis 移除 ----
  var hostContext = globalThis.__lxHostContext;
  var hostSend = globalThis.__lxHostSend;
  var hostLog = globalThis.__lxHostLog;
  var hostRequestStart = globalThis.__lxHostRequestStart;
  var hostRequestCancel = globalThis.__lxHostRequestCancel;
  var hostScheduleTimer = globalThis.__lxHostScheduleTimer;
  var hostCancelTimer = globalThis.__lxHostCancelTimer;
  var hostInvokeResult = globalThis.__lxHostInvokeResult;
  var hostMd5 = globalThis.__lxHostMd5;
  var hostRandomBytes = globalThis.__lxHostRandomBytes;
  var hostAesEncrypt = globalThis.__lxHostAesEncrypt;
  var hostRsaEncrypt = globalThis.__lxHostRsaEncrypt;
  var hostInflate = globalThis.__lxHostInflate;
  var hostDeflate = globalThis.__lxHostDeflate;

  var scriptMeta = {};
  try {
    scriptMeta = JSON.parse(String(hostContext()));
  } catch (e) {
    scriptMeta = {};
  }

  // ---- UTF-8 ----
  function utf8Encode(str) {
    str = String(str);
    var out = [];
    for (var i = 0; i < str.length; i++) {
      var code = str.charCodeAt(i);
      if (code >= 0xD800 && code <= 0xDBFF && i + 1 < str.length) {
        var next = str.charCodeAt(i + 1);
        if (next >= 0xDC00 && next <= 0xDFFF) {
          code = 0x10000 + ((code - 0xD800) << 10) + (next - 0xDC00);
          i++;
        }
      }
      if (code < 0x80) {
        out.push(code);
      } else if (code < 0x800) {
        out.push(0xC0 | (code >> 6), 0x80 | (code & 63));
      } else if (code < 0x10000) {
        out.push(0xE0 | (code >> 12), 0x80 | ((code >> 6) & 63), 0x80 | (code & 63));
      } else {
        out.push(0xF0 | (code >> 18), 0x80 | ((code >> 12) & 63), 0x80 | ((code >> 6) & 63), 0x80 | (code & 63));
      }
    }
    return new Uint8Array(out);
  }

  function utf8Decode(bytes) {
    var out = '';
    var i = 0;
    while (i < bytes.length) {
      var b = bytes[i++];
      if (b < 0x80) {
        out += String.fromCharCode(b);
      } else if (b >= 0xC0 && b < 0xE0) {
        var b2 = bytes[i++];
        out += String.fromCharCode(((b & 31) << 6) | (b2 & 63));
      } else if (b >= 0xE0 && b < 0xF0) {
        var b2e = bytes[i++];
        var b3 = bytes[i++];
        out += String.fromCharCode(((b & 15) << 12) | ((b2e & 63) << 6) | (b3 & 63));
      } else {
        var b2f = bytes[i++];
        var b3f = bytes[i++];
        var b4 = bytes[i++];
        var cp = ((b & 7) << 18) | ((b2f & 63) << 12) | ((b3f & 63) << 6) | (b4 & 63);
        cp -= 0x10000;
        out += String.fromCharCode(0xD800 + (cp >> 10), 0xDC00 + (cp & 1023));
      }
    }
    return out;
  }

  // ---- Base64 / Hex ----
  var B64_CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  var B64_LOOKUP = {};
  (function () {
    for (var i = 0; i < B64_CHARS.length; i++) B64_LOOKUP[B64_CHARS.charAt(i)] = i;
  })();

  function b64EncodeBytes(bytes) {
    var out = '';
    for (var i = 0; i < bytes.length; i += 3) {
      var a = bytes[i];
      var hasB = i + 1 < bytes.length;
      var hasC = i + 2 < bytes.length;
      var b = hasB ? bytes[i + 1] : 0;
      var c = hasC ? bytes[i + 2] : 0;
      out += B64_CHARS.charAt(a >> 2);
      out += B64_CHARS.charAt(((a & 3) << 4) | (b >> 4));
      out += hasB ? B64_CHARS.charAt(((b & 15) << 2) | (c >> 6)) : '=';
      out += hasC ? B64_CHARS.charAt(c & 63) : '=';
    }
    return out;
  }

  function b64DecodeToBytes(str) {
    str = String(str).replace(/[\r\n\s]/g, '');
    var out = [];
    for (var i = 0; i < str.length; i += 4) {
      var c1 = str.charAt(i);
      var c2 = str.charAt(i + 1);
      if (c1 === '=' || c2 === '=' || c1 === '') break;
      var n1 = B64_LOOKUP[c1];
      var n2 = B64_LOOKUP[c2];
      if (n1 === undefined || n2 === undefined) continue;
      var c3 = str.charAt(i + 2);
      var c4 = str.charAt(i + 3);
      var has3 = c3 !== '' && c3 !== '=';
      var has4 = c4 !== '' && c4 !== '=';
      var n3 = has3 ? B64_LOOKUP[c3] : 0;
      var n4 = has4 ? B64_LOOKUP[c4] : 0;
      if ((has3 && n3 === undefined) || (has4 && n4 === undefined)) continue;
      out.push(((n1 << 2) | (n2 >> 4)) & 255);
      if (has3) out.push((((n2 & 15) << 4) | (n3 >> 2)) & 255);
      if (has4) out.push((((n3 & 3) << 6) | n4) & 255);
    }
    return new Uint8Array(out);
  }

  function hexEncodeBytes(bytes) {
    var hex = '0123456789abcdef';
    var out = '';
    for (var i = 0; i < bytes.length; i++) {
      out += hex.charAt(bytes[i] >> 4) + hex.charAt(bytes[i] & 15);
    }
    return out;
  }

  function hexDecodeToBytes(str) {
    str = String(str).replace(/[\r\n\s]/g, '');
    var out = [];
    for (var i = 0; i + 1 < str.length; i += 2) {
      var v = parseInt(str.substr(i, 2), 16);
      if (isNaN(v)) continue;
      out.push(v & 255);
    }
    return new Uint8Array(out);
  }

  function binaryStringToBytes(str) {
    str = String(str);
    var out = new Uint8Array(str.length);
    for (var i = 0; i < str.length; i++) out[i] = str.charCodeAt(i) & 255;
    return out;
  }

  function bytesToBinaryString(bytes) {
    var out = '';
    for (var i = 0; i < bytes.length; i++) out += String.fromCharCode(bytes[i]);
    return out;
  }

  // ---- Buffer 兼容层 ----
  function normalizeEncoding(enc) {
    var e = String(enc || 'utf8').toLowerCase().replace(/_/g, '-');
    if (e === 'utf-8') return 'utf8';
    if (e === 'latin-1') return 'binary';
    if (e === 'us-ascii') return 'ascii';
    return e;
  }

  function makeBuffer(bytes) {
    var buf = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
    try {
      Object.defineProperty(buf, '__isLxBuffer', { value: true, enumerable: false, configurable: true, writable: false });
      Object.defineProperty(buf, 'toString', {
        value: function (encoding, start, end) {
          return bytesToEncodedString(this, encoding, start, end);
        },
        enumerable: false,
        configurable: true,
        writable: true
      });
      Object.defineProperty(buf, 'slice', {
        value: function (start, end) {
          return makeBuffer(new Uint8Array(Array.prototype.slice.call(this, start, end)));
        },
        enumerable: false,
        configurable: true,
        writable: true
      });
    } catch (e) {}
    return buf;
  }

  function bytesToEncodedString(buf, encoding, start, end) {
    var s = start === undefined || start === null ? 0 : Number(start) || 0;
    if (s < 0) s = Math.max(0, buf.length + s);
    var e = end === undefined || end === null ? buf.length : Number(end) || 0;
    if (e < 0) e = Math.max(0, buf.length + e);
    if (e > buf.length) e = buf.length;
    if (s > e) s = e;
    var view = new Uint8Array(buf.buffer, buf.byteOffset + s, e - s);
    var enc = normalizeEncoding(encoding);
    if (enc === 'base64') return b64EncodeBytes(view);
    if (enc === 'hex') return hexEncodeBytes(view);
    if (enc === 'binary' || enc === 'ascii') return bytesToBinaryString(view);
    return utf8Decode(view);
  }

  function bytesFrom(input, encoding) {
    if (input === null || input === undefined) return new Uint8Array(0);
    if (input && (input.__isLxBuffer === true || input instanceof Uint8Array)) return new Uint8Array(input);
    if (input instanceof ArrayBuffer) return new Uint8Array(input.slice(0));
    if (Array.isArray(input)) return new Uint8Array(input);
    var str = String(input);
    var enc = normalizeEncoding(encoding);
    if (enc === 'base64') return b64DecodeToBytes(str);
    if (enc === 'hex') return hexDecodeToBytes(str);
    if (enc === 'binary' || enc === 'ascii') return binaryStringToBytes(str);
    return utf8Encode(str);
  }

  function toBytes(value) {
    if (typeof value === 'string') return utf8Encode(value);
    return bytesFrom(value);
  }

  var BufferPolyfill = {
    from: function (input, encoding) {
      return makeBuffer(bytesFrom(input, encoding));
    },
    alloc: function (size, fill) {
      var n = Math.max(0, Number(size) || 0);
      var arr = new Uint8Array(n);
      if (fill !== undefined) {
        if (typeof fill === 'number') {
          arr.fill(fill & 255);
        } else {
          var f = bytesFrom(fill);
          if (f.length > 0) {
            for (var i = 0; i < n; i++) arr[i] = f[i % f.length];
          }
        }
      }
      return makeBuffer(arr);
    },
    isBuffer: function (obj) {
      return !!(obj && obj.__isLxBuffer === true);
    },
    concat: function (list, totalLength) {
      var arrs = list || [];
      var total = 0;
      for (var i = 0; i < arrs.length; i++) total += arrs[i] ? arrs[i].length : 0;
      if (totalLength !== undefined) total = Number(totalLength) || total;
      var out = new Uint8Array(total);
      var offset = 0;
      for (var j = 0; j < arrs.length; j++) {
        var item = arrs[j];
        if (!item) continue;
        if (offset + item.length > total) {
          out.set(new Uint8Array(item).subarray(0, total - offset), offset);
          break;
        }
        out.set(item, offset);
        offset += item.length;
      }
      return makeBuffer(out);
    },
    byteLength: function (str, encoding) {
      if (typeof str !== 'string') return str && str.length ? str.length : 0;
      return bytesFrom(str, encoding).length;
    }
  };

  globalThis.Buffer = BufferPolyfill;
  globalThis.btoa = function (s) { return b64EncodeBytes(binaryStringToBytes(String(s))); };
  globalThis.atob = function (s) { return bytesToBinaryString(b64DecodeToBytes(String(s))); };

  function TextEncoder() {}
  TextEncoder.prototype.encode = function (str) { return makeBuffer(utf8Encode(String(str))); };
  globalThis.TextEncoder = TextEncoder;

  function TextDecoder() {}
  TextDecoder.prototype.decode = function (input) {
    if (!input) return '';
    return utf8Decode(toBytes(input));
  };
  globalThis.TextDecoder = TextDecoder;

  function URLSearchParamsPolyfill(init) {
    this._pairs = [];
    if (!init) return;
    if (typeof init === 'string') {
      var s = init.charAt(0) === '?' ? init.slice(1) : init;
      if (!s) return;
      var parts = s.split('&');
      for (var i = 0; i < parts.length; i++) {
        if (!parts[i]) continue;
        var idx = parts[i].indexOf('=');
        var k = idx >= 0 ? parts[i].slice(0, idx) : parts[i];
        var v = idx >= 0 ? parts[i].slice(idx + 1) : '';
        try { this.append(decodeURIComponent(k.replace(/\+/g, ' ')), decodeURIComponent(v.replace(/\+/g, ' '))); } catch (e) {}
      }
    } else if (typeof init === 'object') {
      if (Array.isArray(init)) {
        for (var j = 0; j < init.length; j++) this.append(init[j][0], init[j][1]);
      } else {
        for (var key in init) {
          if (Object.prototype.hasOwnProperty.call(init, key)) this.append(key, init[key]);
        }
      }
    }
  }
  URLSearchParamsPolyfill.prototype.append = function (k, v) { this._pairs.push([String(k), String(v)]); };
  URLSearchParamsPolyfill.prototype.set = function (k, v) {
    k = String(k);
    for (var i = this._pairs.length - 1; i >= 0; i--) if (this._pairs[i][0] === k) this._pairs.splice(i, 1);
    this.append(k, v);
  };
  URLSearchParamsPolyfill.prototype.get = function (k) {
    k = String(k);
    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === k) return this._pairs[i][1];
    return null;
  };
  URLSearchParamsPolyfill.prototype.getAll = function (k) {
    k = String(k);
    var list = [];
    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === k) list.push(this._pairs[i][1]);
    return list;
  };
  URLSearchParamsPolyfill.prototype.has = function (k) { return this.get(k) !== null; };
  URLSearchParamsPolyfill.prototype.delete = function (k) {
    k = String(k);
    for (var i = this._pairs.length - 1; i >= 0; i--) if (this._pairs[i][0] === k) this._pairs.splice(i, 1);
  };
  URLSearchParamsPolyfill.prototype.toString = function () {
    var parts = [];
    for (var i = 0; i < this._pairs.length; i++) {
      parts.push(encodeURIComponent(this._pairs[i][0]) + '=' + encodeURIComponent(this._pairs[i][1]));
    }
    return parts.join('&');
  };
  globalThis.URLSearchParams = URLSearchParamsPolyfill;

  // ---- 安全 console ----
  function fmtArg(v) {
    if (typeof v === 'string') return v;
    if (v === null) return 'null';
    if (v === undefined) return 'undefined';
    if (v && v.__isLxBuffer === true) return '<Buffer ' + v.length + '>';
    if (typeof v === 'object') {
      try { return JSON.stringify(v); } catch (e) { return String(v); }
    }
    return String(v);
  }
  function writeLog(level, args) {
    var parts = [];
    for (var i = 0; i < args.length; i++) parts.push(fmtArg(args[i]));
    var text = parts.join(' ');
    if (text.length > 4000) text = text.slice(0, 4000) + '...';
    try { hostLog(String(level), text); } catch (e) {}
  }
  var consoleObj = {};
  var consoleLevels = ['log', 'info', 'warn', 'error', 'debug', 'trace'];
  for (var ci = 0; ci < consoleLevels.length; ci++) {
    (function (level) {
      consoleObj[level] = function () { writeLog(level, Array.prototype.slice.call(arguments)); };
    })(consoleLevels[ci]);
  }
  globalThis.console = consoleObj;

  // ---- 定时器 ----
  var timerSeq = 1;
  var timers = new Map();
  function scheduleTimer(cb, delay, args, repeat) {
    var id = timerSeq++;
    var ms = Number(delay);
    if (!isFinite(ms) || ms < 0) ms = 0;
    if (ms > 2147483647) ms = 2147483647;
    timers.set(id, { cb: cb, args: args, repeat: repeat, delay: ms });
    try { hostScheduleTimer(id, Math.floor(ms)); } catch (e) { timers.delete(id); }
    return id;
  }
  function clearTimerById(id) {
    id = Number(id);
    if (!timers.has(id)) return;
    timers.delete(id);
    try { hostCancelTimer(id); } catch (e) {}
  }
  globalThis.setTimeout = function (cb, delay) {
    return scheduleTimer(cb, delay, Array.prototype.slice.call(arguments, 2), false);
  };
  globalThis.setInterval = function (cb, delay) {
    var ms = Number(delay);
    if (!isFinite(ms) || ms < 10) ms = 10;
    return scheduleTimer(cb, ms, Array.prototype.slice.call(arguments, 2), true);
  };
  globalThis.clearTimeout = function (id) { clearTimerById(id); };
  globalThis.clearInterval = function (id) { clearTimerById(id); };
  globalThis.queueMicrotask = function (cb) { Promise.resolve().then(cb); };

  // ---- 事件收发 ----
  var handlers = { request: null };
  var pendingRequests = new Map();
  var invokeSeq = 1;

  function hostEvent(event, data) {
    return JSON.parse(JSON.stringify({ event: event, data: data }));
  }

  function lxSend(eventName, data) {
    if (eventName !== 'inited' && eventName !== 'updateAlert' && eventName !== 'response') {
      return Promise.reject(new Error('The event is not supported: ' + eventName));
    }
    var json;
    try {
      json = JSON.stringify(hostEvent(eventName, data));
    } catch (e) {
      return Promise.reject(e);
    }
    try {
      hostSend(json);
      return Promise.resolve();
    } catch (e) {
      return Promise.reject(e);
    }
  }

  function lxOn(eventName, handler) {
    if (eventName !== 'request') {
      return Promise.reject(new Error('The event is not supported: ' + eventName));
    }
    handlers.request = handler;
    return Promise.resolve();
  }

  function encodeBodyOption(value) {
    if (value === null || value === undefined) return null;
    if (typeof value === 'string') return { kind: 'text', value: value };
    if (value && (value.__isLxBuffer === true || value instanceof Uint8Array || value instanceof ArrayBuffer)) {
      var bytes = value instanceof ArrayBuffer ? new Uint8Array(value) : new Uint8Array(value);
      return { kind: 'bytes', base64: b64EncodeBytes(bytes) };
    }
    if (typeof value === 'object') {
      try { return { kind: 'json', value: JSON.stringify(value) }; } catch (e) { return { kind: 'text', value: String(value) }; }
    }
    return { kind: 'text', value: String(value) };
  }

  function encodeForm(form) {
    if (!form || typeof form !== 'object') return null;
    var fields = [];
    for (var k in form) {
      if (!Object.prototype.hasOwnProperty.call(form, k)) continue;
      var v = form[k];
      if (v && (v.__isLxBuffer === true || v instanceof Uint8Array || v instanceof ArrayBuffer)) {
        var bytes = v instanceof ArrayBuffer ? new Uint8Array(v) : new Uint8Array(v);
        fields.push({ name: String(k), bytesBase64: b64EncodeBytes(bytes) });
      } else {
        fields.push({ name: String(k), value: String(v) });
      }
    }
    return fields;
  }

  function encodeFormData(formData) {
    if (!formData || typeof formData !== 'object') return null;
    var fields = [];
    for (var k in formData) {
      if (!Object.prototype.hasOwnProperty.call(formData, k)) continue;
      var v = formData[k];
      if (v && typeof v === 'object' && !(v.__isLxBuffer === true) && !(v instanceof Uint8Array) && !(v instanceof ArrayBuffer)) {
        var obj = { name: String(k) };
        if (v.value !== undefined) obj.value = String(v.value);
        if (v.bytes !== undefined) obj.bytesBase64 = b64EncodeBytes(toBytes(v.bytes));
        if (v.filename !== undefined) obj.fileName = String(v.filename);
        if (v.contentType !== undefined) obj.contentType = String(v.contentType);
        fields.push(obj);
      } else if (v && (v.__isLxBuffer === true || v instanceof Uint8Array || v instanceof ArrayBuffer)) {
        var b = v instanceof ArrayBuffer ? new Uint8Array(v) : new Uint8Array(v);
        fields.push({ name: String(k), bytesBase64: b64EncodeBytes(b), fileName: String(k) });
      } else {
        fields.push({ name: String(k), value: String(v) });
      }
    }
    return fields;
  }

  function lxRequest(url, options, callback) {
    if (typeof options === 'function') {
      callback = options;
      options = {};
    }
    options = options || {};
    var wire = {
      url: String(url),
      method: options.method ? String(options.method) : 'GET',
      headers: {},
      timeout: options.timeout,
      body: encodeBodyOption(options.body),
      form: null,
      formData: null
    };
    if (options.headers && typeof options.headers === 'object') {
      for (var hk in options.headers) {
        if (!Object.prototype.hasOwnProperty.call(options.headers, hk)) continue;
        wire.headers[String(hk)] = String(options.headers[hk]);
      }
    }
    if (options.form) {
      wire.form = encodeForm(options.form);
    } else if (options.formData) {
      wire.formData = encodeFormData(options.formData);
    }

    var id;
    try {
      id = String(hostRequestStart(JSON.stringify(wire)));
    } catch (e) {
      Promise.resolve().then(function () {
        if (typeof callback === 'function') {
          try { callback(e, null, null); } catch (err) { console.error(err); }
        }
      });
      return function () {};
    }

    var entry = { callback: callback, cancelled: false };
    pendingRequests.set(id, entry);

    return function cancel() {
      if (entry.cancelled) return;
      entry.cancelled = true;
      pendingRequests.delete(id);
      try { hostRequestCancel(id); } catch (e) {}
    };
  }

  function lxUtilsCrypto() {
    return {
      md5: function (str) {
        return String(hostMd5(String(str)));
      },
      randomBytes: function (size) {
        var n = Math.max(0, Math.floor(Number(size) || 0));
        if (n > 1048576) n = 1048576;
        return makeBuffer(b64DecodeToBytes(String(hostRandomBytes(n))));
      },
      aesEncrypt: function (buffer, mode, key, iv) {
        var dataB64 = b64EncodeBytes(toBytes(buffer));
        var keyB64 = b64EncodeBytes(toBytes(key));
        var ivB64 = iv === undefined || iv === null ? '' : b64EncodeBytes(toBytes(iv));
        var outB64 = String(hostAesEncrypt(dataB64, String(mode), keyB64, ivB64));
        return makeBuffer(b64DecodeToBytes(outB64));
      },
      rsaEncrypt: function (buffer, key) {
        var bytes = toBytes(buffer);
        if (bytes.length < 128) {
          var padded = new Uint8Array(128);
          padded.set(bytes, 128 - bytes.length);
          bytes = padded;
        }
        var outB64 = String(hostRsaEncrypt(b64EncodeBytes(bytes), String(key)));
        return makeBuffer(b64DecodeToBytes(outB64));
      }
    };
  }

  var lx = {
    EVENT_NAMES: {
      request: 'request',
      inited: 'inited',
      updateAlert: 'updateAlert',
      response: 'response'
    },
    version: '2.0.0',
    env: 'desktop',
    currentScriptInfo: {
      name: scriptMeta.name || '',
      description: scriptMeta.description || '',
      version: scriptMeta.version || '',
      author: scriptMeta.author || '',
      homepage: scriptMeta.homepage || '',
      rawScript: scriptMeta.rawScript || ''
    },
    request: lxRequest,
    on: lxOn,
    send: lxSend,
    utils: {
      buffer: {
        from: function () { return BufferPolyfill.from.apply(BufferPolyfill, arguments); },
        bufToString: function (buf, format) {
          return bytesToEncodedString(makeBuffer(toBytes(buf)), format, 0, undefined);
        }
      },
      crypto: lxUtilsCrypto(),
      zlib: {
        inflate: function (buf) {
          return new Promise(function (resolve, reject) {
            try {
              var out = String(hostInflate(b64EncodeBytes(toBytes(buf))));
              resolve(makeBuffer(b64DecodeToBytes(out)));
            } catch (e) { reject(e); }
          });
        },
        deflate: function (buf) {
          return new Promise(function (resolve, reject) {
            try {
              var out = String(hostDeflate(b64EncodeBytes(toBytes(buf))));
              resolve(makeBuffer(b64DecodeToBytes(out)));
            } catch (e) { reject(e); }
          });
        }
      }
    }
  };

  globalThis.lx = lx;

  // ---- 宿主 -> JS 回调入口（无特权，仅用于完成自身请求/触发自身定时器） ----
  function fireTimer(id) {
    id = Number(id);
    var t = timers.get(id);
    if (!t) return;
    if (!t.repeat) timers.delete(id);
    try {
      if (typeof t.cb === 'function') {
        t.cb.apply(null, t.args);
      } else if (typeof t.cb === 'string') {
        (0, eval)(t.cb);
      }
    } catch (e) {
      console.error(e);
    }
    if (t.repeat && timers.get(id) === t) {
      try { hostScheduleTimer(id, Math.max(10, t.delay || 10)); } catch (e2) {}
    }
  }

  function parseResponseBody(text) {
    if (typeof text !== 'string') return text;
    var trimmed = text.trim();
    if (!trimmed) return text;
    var first = trimmed.charAt(0);
    if (first === '{' || first === '[' || first === '"' || first === '-' || (first >= '0' && first <= '9') || trimmed === 'true' || trimmed === 'false' || trimmed === 'null') {
      try { return JSON.parse(trimmed); } catch (e) {}
    }
    return text;
  }

  function completeRequest(id, ok, payloadJson) {
    id = String(id);
    var entry = pendingRequests.get(id);
    if (!entry) return;
    pendingRequests.delete(id);
    var data = null;
    try { data = JSON.parse(String(payloadJson)); } catch (e) { data = null; }
    if (ok === true) {
      if (!data) data = {};
      var text = typeof data.bodyText === 'string' ? data.bodyText : '';
      var raw;
      if (typeof data.rawBase64 === 'string') {
        raw = makeBuffer(b64DecodeToBytes(data.rawBase64));
      } else {
        raw = makeBuffer(utf8Encode(text));
      }
      var parsed = parseResponseBody(text);
      var resp = {
        statusCode: data.statusCode,
        statusMessage: data.statusMessage || '',
        headers: data.headers || {},
        bytes: typeof data.bytes === 'number' ? data.bytes : raw.length,
        raw: raw,
        body: parsed
      };
      if (typeof entry.callback === 'function') {
        try { entry.callback.call(null, null, resp, parsed); } catch (e) { console.error(e); }
      }
    } else {
      var err = new Error((data && data.message) ? String(data.message) : 'Request failed');
      if (data && data.code) err.code = String(data.code);
      if (typeof entry.callback === 'function') {
        try { entry.callback.call(null, err, null, null); } catch (e2) { console.error(e2); }
      }
    }
  }

  function invokeMusicUrl(callId, payloadJson) {
    callId = String(callId);
    function fail(message, code) {
      try { hostInvokeResult(callId, false, JSON.stringify({ message: String(message), code: code || null })); } catch (e) {}
    }
    var payload;
    try { payload = JSON.parse(String(payloadJson)); } catch (e) { return fail(e && e.message ? e.message : String(e), 'BAD_PAYLOAD'); }
    var handler = handlers.request;
    if (typeof handler !== 'function') return fail('Request handler is not defined', 'NO_HANDLER');
    var ret;
    try {
      ret = handler.call(undefined, { source: payload.source, action: payload.action, info: payload.info });
    } catch (e) {
      return fail(e && e.message ? e.message : String(e), e && e.code ? e.code : null);
    }
    if (!ret || typeof ret.then !== 'function') {
      return fail('Request handler must return a Promise', 'INVALID_HANDLER_RESULT');
    }
    ret.then(function (url) {
      try { hostInvokeResult(callId, true, JSON.stringify({ url: url })); } catch (e) {}
    }, function (err) {
      var msg = err && err.message ? err.message : String(err);
      var code = err && err.code ? err.code : null;
      fail(msg, code);
    });
  }

  function defineHidden(name, value) {
    try {
      Object.defineProperty(globalThis, name, { value: value, enumerable: false, configurable: false, writable: false });
    } catch (e) {
      globalThis[name] = value;
    }
  }
  defineHidden('__lxBridgeComplete', completeRequest);
  defineHidden('__lxBridgeFireTimer', fireTimer);
  defineHidden('__lxInvokeMusicUrl', invokeMusicUrl);

  // ---- 删除宿主绑定，避免脚本直接访问 ----
  var hostNames = [
    '__lxHostContext', '__lxHostSend', '__lxHostLog', '__lxHostRequestStart', '__lxHostRequestCancel',
    '__lxHostScheduleTimer', '__lxHostCancelTimer', '__lxHostInvokeResult', '__lxHostMd5', '__lxHostRandomBytes',
    '__lxHostAesEncrypt', '__lxHostRsaEncrypt', '__lxHostInflate', '__lxHostDeflate'
  ];
  for (var hi = 0; hi < hostNames.length; hi++) {
    var hn = hostNames[hi];
    try { delete globalThis[hn]; } catch (e) {}
    try {
      if (globalThis[hn] !== undefined) globalThis[hn] = undefined;
    } catch (e2) {}
  }
})();
""".trimIndent()
}
