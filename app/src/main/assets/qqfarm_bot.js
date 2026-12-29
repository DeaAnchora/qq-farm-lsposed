/*
 * qqfarm_bot.js — 《QQ经典农场》(appid 1112386029) 自动化引擎
 * 由 LSPosed 模块 io.github.deaanchora.qqfarm 注入到 QQ 小程序 MAIN ScriptRuntime (V8) 中执行。
 *
 * 设计约束：
 *  1) 只复用游戏自身已建立的连接 / 加密 / 会话（NetControl.sendMsg），不重建鉴权链路。
 *  2) 所有 hook 均 try/catch 包裹，严禁破坏宿主原逻辑。
 *  3) 请求/回包字段严格对齐 analysis/QQ9375_OFFLINE_SCHEMA.json 与
 *     analysis/QQ9375_HOOK_AND_SCHEMA.md 中已核实的 tag。
 *  4) 绝不打印 token / cookie / 加密后正文；只输出业务字段与状态。
 */
(function () {
    'use strict';

    var G = (typeof globalThis !== 'undefined') ? globalThis
        : (typeof window !== 'undefined') ? window
            : (typeof GameGlobal !== 'undefined') ? GameGlobal : this;

    if (!G) { return; }
    if (G.__qqFarmAuto && G.__qqFarmAuto.__installed____) { return; }

    var BOT_VERSION = '1.1.4';
    var BRIDGE_TAG = '[QQFARM_BRIDGE]';

    // ---------------------------------------------------------------------
    // 0. 日志 / 桥接
    // ---------------------------------------------------------------------
    var logs = [];

    function ts() { return Date.now(); }

    function toEpochMs(value) {
        return value > 0 ? (value < 1e12 ? value * 1000 : value) : 0;
    }

    function formatRemain(ms) {
        var seconds = Math.ceil(Math.max(0, ms) / 1000);
        if (seconds >= 86400) { return Math.floor(seconds / 86400) + '天' + Math.floor(seconds % 86400 / 3600) + '小时'; }
        if (seconds >= 3600) { return Math.floor(seconds / 3600) + '小时' + Math.floor(seconds % 3600 / 60) + '分'; }
        if (seconds >= 60) { return Math.floor(seconds / 60) + '分' + seconds % 60 + '秒'; }
        return seconds + '秒';
    }

    function formatClock(tsMs) {
        var date = new Date(tsMs);
        function pad(n) { return n < 10 ? '0' + n : String(n); }
        return pad(date.getHours()) + ':' + pad(date.getMinutes()) + ':' + pad(date.getSeconds());
    }

    function pushLog(level, msg) {
        var item = { ts: ts(), level: level || 'info', msg: String(msg == null ? '' : msg) };
        logs.push(item);
        if (logs.length > 50) { logs.splice(0, logs.length - 50); }
        emit({ type: 'log', level: item.level, msg: item.msg, ts: item.ts });
        return item;
    }

    function log() {
        var parts = [];
        for (var i = 0; i < arguments.length; i++) { parts.push(String(arguments[i])); }
        pushLog('info', parts.join(' '));
    }
    function warn() {
        var parts = [];
        for (var i = 0; i < arguments.length; i++) { parts.push(String(arguments[i])); }
        pushLog('warn', parts.join(' '));
    }
    function errorLog() {
        var parts = [];
        for (var i = 0; i < arguments.length; i++) { parts.push(String(arguments[i])); }
        pushLog('error', parts.join(' '));
    }

    function getTritonLogScript() {
        var tt = G.__TT__GLOBAL__;
        var roots = [G.__ttObjdec__, G, tt && tt.__ttObjdec__];
        for (var i = 0; i < roots.length; i++) {
            var triton = roots[i] && roots[i].Triton;
            var script = triton && triton.Script;
            if (script && typeof script._log === 'function') { return script; }
        }
        return null;
    }

    /** JS -> Java：原生事件获确认后不再写日志，避免重复上报。 */
    function emit(payload) {
        var text;
        try { text = JSON.stringify(payload); } catch (e) { return; }
        if (!text) { return; }
        var tt = G.__TT__GLOBAL__;
        var objdec = G.__ttObjdec__;
        var nativeTargets = [
            ['QQJSCore', G.QQJSCore],
            ['window.QQJSCore', G.window && G.window.QQJSCore],
            ['__TT__GLOBAL__.QQJSCore', tt && tt.QQJSCore],
            ['WeixinJSCore', G.WeixinJSCore],
            ['NativeGlobal', G.NativeGlobal],
            ['Triton.Script', G.Triton && G.Triton.Script],
            ['__ttObjdec__.Triton.Script', objdec && objdec.Triton && objdec.Triton.Script],
            ['globalThis', G]
        ];
        for (var i = 0; i < nativeTargets.length; i++) {
            try {
                var target = nativeTargets[i][1];
                if (target && typeof target.invokeHandler === 'function') {
                    var ret = target.invokeHandler('__qqfarm_bridge__', text, 0);
                    if (typeof ret === 'string' && ret.indexOf('"ok":true') >= 0) {
                        state.lastBridgeChannel = nativeTargets[i][0];
                        return;
                    }
                }
            } catch (e) { }
        }
        try {
            if (typeof G.__qqfarmEmit === 'function') {
                G.__qqfarmEmit(text);
                state.lastBridgeChannel = '__qqfarmEmit';
                return;
            }
        } catch (e) { }
        try {
            var br = G.WeixinJSBridge || (G.window && G.window.WeixinJSBridge);
            if (br && typeof br.invoke === 'function') {
                // 没有同步确认，继续尝试日志兜底。
                br.invoke('__qqfarm_bridge__', { data: text }, function () { });
            }
        } catch (e) { }
        var line = BRIDGE_TAG + text;
        try {
            var script = getTritonLogScript();
            if (script) {
                script._log(line);
                state.lastBridgeChannel = 'Triton._log';
                return;
            }
        } catch (e) { }
        try {
            if (typeof console !== 'undefined' && console) {
                // QGameAndroid.js 的发布版过滤 console.log，但保留 error。
                if (typeof console.error === 'function') {
                    console.error(line);
                    state.lastBridgeChannel = 'console.error';
                    return;
                }
                if (typeof console.log === 'function') {
                    console.log(line);
                    state.lastBridgeChannel = 'console.log';
                    return;
                }
            }
        } catch (e) { }
        try {
            if (typeof print === 'function') {
                print(line);
                state.lastBridgeChannel = 'print';
            }
        } catch (e) { }
    }

    function emitStatus() {
        emit({
            type: 'status',
            ts: ts(),
            running: !!state.running,
            busy: !!state.busy,
            consecutiveErrors: state.consecutiveErrors,
            lastRunAt: state.lastRunAt,
            nextRunAt: state.nextRunAt,
            nextRunReason: state.nextRunReason,
            nextHarvestAt: state.nextHarvestAt,
            nextHarvestReason: state.nextHarvestReason,
            harvestScheduleKnown: state.harvestScheduleKnown,
            farmNextAt: state.farmNextAt,
            ranchNextAt: state.ranchNextAt,
            smartSchedule: !!state.cfg.smartSchedule,
            summary: state.lastSummary || ''
        });
    }

    // ---------------------------------------------------------------------
    // 1. 极简 protobuf 编解码（tag 严格取自离线 schema）
    // ---------------------------------------------------------------------
    var PB = (function () {
        function utf8Bytes(str) {
            var out = [];
            for (var i = 0; i < str.length; i++) {
                var c = str.charCodeAt(i);
                if (c < 0x80) { out.push(c); }
                else if (c < 0x800) { out.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f)); }
                else if (c >= 0xd800 && c <= 0xdbff && i + 1 < str.length) {
                    var c2 = str.charCodeAt(i + 1);
                    var cp = 0x10000 + ((c - 0xd800) << 10) + (c2 - 0xdc00);
                    out.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3f), 0x80 | ((cp >> 6) & 0x3f), 0x80 | (cp & 0x3f));
                    i++;
                } else { out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f)); }
            }
            return out;
        }

        function Writer() { this.b = []; }
        Writer.prototype.raw = function (arr) {
            for (var i = 0; i < arr.length; i++) { this.b.push(arr[i] & 0xff); }
            return this;
        };
        Writer.prototype.varint = function (v) {
            if (typeof v === 'bigint') {
                var big = v;
                if (big < 0n) { big = big + (1n << 64n); }
                while (big > 127n) { this.b.push(Number(big & 127n) | 0x80); big >>= 7n; }
                this.b.push(Number(big));
                return this;
            }
            var n = Math.floor(Number(v) || 0);
            if (n < 0) {
                // 负数按 64 位补码编码
                var b = BigInt(n);
                b = b + (1n << 64n);
                while (b > 127n) { this.b.push(Number(b & 127n) | 0x80); b >>= 7n; }
                this.b.push(Number(b));
                return this;
            }
            while (n > 127) { this.b.push((n & 0x7f) | 0x80); n = Math.floor(n / 128); }
            this.b.push(n);
            return this;
        };
        Writer.prototype.tag = function (field, wire) { return this.varint(field * 8 + wire); };
        Writer.prototype.int = function (field, v) {
            if (v === undefined || v === null || v === 0) { return this; }
            this.tag(field, 0); this.varint(v); return this;
        };
        Writer.prototype.bool = function (field, v) {
            if (!v) { return this; }
            this.tag(field, 0); this.varint(1); return this;
        };
        Writer.prototype.string = function (field, v) {
            if (v === undefined || v === null || v === '') { return this; }
            var bytes = utf8Bytes(String(v));
            this.tag(field, 2); this.varint(bytes.length); this.raw(bytes); return this;
        };
        Writer.prototype.bytes = function (field, buf) {
            if (!buf || !buf.length) { return this; }
            this.tag(field, 2); this.varint(buf.length); this.raw(buf); return this;
        };
        Writer.prototype.message = function (field, w) { return this.bytes(field, w.finish()); };
        /** repeated int64，逐个 tag+varint（unpacked，服务端两种都接受） */
        Writer.prototype.intList = function (field, arr) {
            if (!arr || !arr.length) { return this; }
            for (var i = 0; i < arr.length; i++) { this.int(field, arr[i]); }
            return this;
        };
        Writer.prototype.packedIntList = function (field, arr) {
            if (!arr || !arr.length) { return this; }
            var packed = new Writer();
            for (var i = 0; i < arr.length; i++) { packed.varint(arr[i]); }
            return this.bytes(field, packed.b);
        };
        Writer.prototype.messageList = function (field, list, writerFactory) {
            if (!list || !list.length) { return this; }
            for (var i = 0; i < list.length; i++) {
                var w = writerFactory(list[i], i);
                if (w) { this.message(field, w); }
            }
            return this;
        };
        Writer.prototype.finish = function () {
            var u8 = new Uint8Array(this.b.length);
            for (var i = 0; i < this.b.length; i++) { u8[i] = this.b[i]; }
            return u8;
        };

        function Reader(buf) {
            if (buf instanceof Uint8Array || buf instanceof ArrayBuffer) { this.b = buf instanceof ArrayBuffer ? new Uint8Array(buf) : buf; }
            else if (buf && buf.buffer) { this.b = new Uint8Array(buf.buffer, buf.byteOffset || 0, buf.byteLength || 0); }
            else { this.b = new Uint8Array(0); }
            this.p = 0; this.n = this.b.length;
        }
        Reader.prototype.eof = function () { return this.p >= this.n; };
        Reader.prototype.varint = function () {
            var shift = 0, result = 0;
            while (this.p < this.n) {
                var byte = this.b[this.p++];
                if (shift < 28) { result += (byte & 0x7f) << shift; }
                else { result += (byte & 0x7f) * Math.pow(2, shift); }
                if (!(byte & 0x80)) { return result; }
                shift += 7;
                if (shift > 63) { break; }
            }
            return result;
        };
        Reader.prototype.skip = function (wire) {
            if (wire === 0) { this.varint(); }
            else if (wire === 2) { var l = this.varint(); this.p += l; }
            else if (wire === 5) { this.p += 4; }
            else if (wire === 1) { this.p += 8; }
            else { this.p = this.n; }
        };
        Reader.prototype.bytes = function (len) { var v = this.b.subarray(this.p, this.p + len); this.p += len; return v; };

        /** 解析一层消息 -> { tag: [ {w, v} ] } */
        function parse(buf) {
            var r = new Reader(buf), out = {};
            while (!r.eof()) {
                var key = r.varint();
                if (!key) { break; }
                var field = Math.floor(key / 8), wire = key & 7, val;
                if (wire === 0) { val = r.varint(); }
                else if (wire === 2) { val = r.bytes(r.varint()); }
                else if (wire === 5) { val = r.bytes(4); }
                else if (wire === 1) { val = r.bytes(8); }
                else { r.skip(wire); continue; }
                (out[field] || (out[field] = [])).push({ w: wire, v: val });
            }
            return out;
        }

        function entries(msg, field) { return (msg && msg[field]) || []; }
        function has(msg, field) { return entries(msg, field).length > 0; }
        function n(msg, field, def) {
            var list = entries(msg, field);
            if (!list.length) { return def === undefined ? 0 : def; }
            for (var i = list.length - 1; i >= 0; i--) { if (list[i].w === 0) { return list[i].v; } }
            return def === undefined ? 0 : def;
        }
        function s(msg, field, def) {
            var list = entries(msg, field);
            for (var i = list.length - 1; i >= 0; i--) {
                if (list[i].w === 2) { return utf8Decode(list[i].v); }
            }
            return def === undefined ? '' : def;
        }
        function bo(msg, field) { return n(msg, field, 0) !== 0; }
        function sub(msg, field) {
            var list = entries(msg, field);
            for (var i = list.length - 1; i >= 0; i--) {
                if (list[i].w === 2) { return parse(list[i].v); }
            }
            return null;
        }
        function list(msg, field) {
            var out = [], items = entries(msg, field);
            for (var i = 0; i < items.length; i++) {
                if (items[i].w === 2) { out.push(parse(items[i].v)); }
            }
            return out;
        }
        /** repeated int64：同时兼容 packed 与 unpacked */
        function intList(msg, field) {
            var out = [], items = entries(msg, field);
            for (var i = 0; i < items.length; i++) {
                if (items[i].w === 0) { out.push(items[i].v); }
                else if (items[i].w === 2) {
                    var r = new Reader(items[i].v);
                    while (!r.eof()) { out.push(r.varint()); }
                }
            }
            return out;
        }
        function int(msg, field, def) { return n(msg, field, def); }
        function bytesList(msg, field) {
            var out = [], items = entries(msg, field);
            for (var i = 0; i < items.length; i++) { if (items[i].w === 2) { out.push(items[i].v); } }
            return out;
        }
        function utf8Decode(bytes) {
            var out = '', i = 0;
            while (i < bytes.length) {
                var b = bytes[i++];
                if (b < 0x80) { out += String.fromCharCode(b); }
                else if (b < 0xe0) { out += String.fromCharCode(((b & 0x1f) << 6) | (bytes[i++] & 0x3f)); }
                else if (b < 0xf0) {
                    out += String.fromCharCode(((b & 0x0f) << 12) | ((bytes[i++] & 0x3f) << 6) | (bytes[i++] & 0x3f));
                } else {
                    var cp = ((b & 0x07) << 18) | ((bytes[i++] & 0x3f) << 12) | ((bytes[i++] & 0x3f) << 6) | (bytes[i++] & 0x3f);
                    cp -= 0x10000;
                    out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
                }
            }
            return out;
        }
        /** 统一成一个 Uint8Array（兼容 base64 字符串 / 普通数组 / ArrayBuffer） */
        function toBytes(body) {
            if (!body) { return null; }
            if (body instanceof Uint8Array) { return body; }
            if (typeof ArrayBuffer !== 'undefined' && body instanceof ArrayBuffer) { return new Uint8Array(body); }
            if (body && body.buffer && typeof body.byteLength === 'number') {
                return new Uint8Array(body.buffer, body.byteOffset || 0, body.byteLength);
            }
            if (typeof body === 'string') {
                var s = body, out = [], i = 0, map = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
                while (i < s.length) {
                    var c1 = map.indexOf(s.charAt(i++)); if (c1 < 0) { break; }
                    var c2 = map.indexOf(s.charAt(i++));
                    var c3 = map.indexOf(s.charAt(i++));
                    var c4 = map.indexOf(s.charAt(i++));
                    out.push((c1 << 2) | (c2 >> 4));
                    if (c3 >= 0) { out.push(((c2 & 15) << 4) | (c3 >> 2)); }
                    if (c4 >= 0) { out.push(((c3 & 3) << 6) | c4); }
                }
                return new Uint8Array(out);
            }
            if (Array.isArray(body)) { return new Uint8Array(body); }
            return null;
        }

        return {
            Writer: Writer, Reader: Reader, parse: parse, toBytes: toBytes,
            has: has, num: n, int: int, str: s, bool: bo, sub: sub, list: list,
            intList: intList, bytesList: bytesList, utf8Decode: utf8Decode
        };
    })();

    // ---------------------------------------------------------------------
    // 2. 请求编码器（tag 见 QQ9375_HOOK_AND_SCHEMA.md）
    // ---------------------------------------------------------------------
    var ENC = {
        empty: function () { return new Uint8Array(0); },
        getBag: function (sceneId) {
            return new PB.Writer().int(1, sceneId || 1).int(2, 0).finish();
        },
        mallList: function (slotType, sceneId) {
            return new PB.Writer().int(1, slotType).bool(2, false).int(3, sceneId).finish();
        },
        purchase: function (id) {
            return new PB.Writer().int(1, id).int(2, 1).finish();
        },
        reportShare: function (id, docId, params, channel) {
            var w = new PB.Writer().int(1, id);
            if (Array.isArray(params) && params.length) { w.packedIntList(2, params); }
            if (channel > 0) { w.int(3, channel); }
            if (docId > 0) { w.int(4, docId); }
            return w.finish();
        },
        claimShare: function (id) {
            return new PB.Writer().int(1, id).finish();
        },
        mysteryBuy: function (goodsId) {
            return new PB.Writer().int(1, goodsId).finish();
        },

        allLands: function (hostGid) {
            var w = new PB.Writer();
            w.int(1, hostGid || 0);
            return w.finish();
        },
        landIds: function (landIds) {
            var w = new PB.Writer();
            w.intList(1, landIds);
            return w.finish();
        },
        harvest: function (landIds, hostGid) {
            var w = new PB.Writer();
            w.intList(1, landIds);
            w.int(2, hostGid || 0);
            w.bool(3, false);
            return w.finish();
        },
        plant: function (groups) {
            // groups: [{seedId, landIds}]
            var w = new PB.Writer();
            for (var i = 0; i < groups.length; i++) {
                var g = groups[i];
                var inner = new PB.Writer();
                inner.int(1, g.seedId);
                inner.packedIntList(2, g.landIds);
                inner.bool(3, false);
                w.message(2, inner);
            }
            return w.finish();
        },
        sell: function (items) {
            var w = new PB.Writer();
            for (var i = 0; i < items.length; i++) {
                var inner = new PB.Writer();
                inner.int(1, items[i].id);
                inner.int(2, items[i].count);
                if (items[i].uid > 0) { inner.int(6, items[i].uid); }
                w.message(1, inner);
            }
            return w.finish();
        },
        shopProfiles: function (sceneId) {
            var w = new PB.Writer(); w.int(1, sceneId || 0); return w.finish();
        },
        shopInfo: function (shopId) {
            var w = new PB.Writer(); w.int(1, shopId); return w.finish();
        },
        buyGoods: function (goodsId, num, price) {
            var w = new PB.Writer();
            w.int(1, goodsId); w.int(2, num); w.int(3, price);
            return w.finish();
        },
        taskInfo: function (sceneId) {
            var w = new PB.Writer(); w.int(1, sceneId || 0); return w.finish();
        },
        batchClaim: function (ids) {
            var w = new PB.Writer(); w.intList(1, ids); return w.finish();
        },
        claimTask: function (id) {
            var w = new PB.Writer(); w.int(1, id); w.bool(2, false); return w.finish();
        },
        claimDaily: function (type, pointIds) {
            var w = new PB.Writer(); w.int(1, type); w.intList(2, pointIds); return w.finish();
        },
        ranchDetail: function (hostGid, instIds) {
            var w = new PB.Writer();
            w.int(1, hostGid || 0);
            w.intList(2, instIds || []);
            return w.finish();
        },
        placeAnimal: function (items) {
            return new PB.Writer().messageList(1, items, function (item) {
                var cubItemId = Number(item.cub_item_id || item.giant_cub_item_id || 0);
                var w = new PB.Writer().int(1, item.ranch_inst_id).int(2, item.animal_id);
                if (cubItemId > 0) { w.int(4, cubItemId); }
                return w;
            }).finish();
        },
        triggerProduce: function (hostGid, targets) {
            return new PB.Writer().int(1, hostGid || 0)
                .messageList(2, targets, function (t) {
                    return new PB.Writer().int(1, t.ranch_inst_id).int(2, t.animal_inst_id);
                }).finish();
        },
        harvestRanch: function (op, instIds, animals, shelves) {
            var w = new PB.Writer();
            w.intList(2, instIds || []);
            w.int(3, op);
            if (animals && animals.length) {
                for (var i = 0; i < animals.length; i++) {
                    var a = new PB.Writer();
                    a.int(1, animals[i].ranch_inst_id);
                    a.int(2, animals[i].animal_inst_id);
                    w.message(4, a);
                }
            }
            if (shelves && shelves.length) {
                for (var j = 0; j < shelves.length; j++) {
                    var sh = new PB.Writer();
                    sh.int(1, shelves[j].ranch_inst_id);
                    sh.int(2, shelves[j].slot_index);
                    w.message(5, sh);
                }
            }
            return w.finish();
        },
        cleanAllRanch: function (hostGid, instIds) {
            var w = new PB.Writer();
            w.int(1, hostGid || 0);
            w.intList(2, instIds || []);
            return w.finish();
        },
        feedAnimal: function (targets, bucketType) {
            var w = new PB.Writer();
            for (var i = 0; i < targets.length; i++) {
                var a = new PB.Writer();
                a.int(1, targets[i].ranch_inst_id);
                a.int(2, targets[i].animal_inst_id);
                w.message(1, a);
            }
            w.int(2, bucketType || 1);
            return w.finish();
        },
        addFeed: function (instanceId, count, useGold, hostGid) {
            var w = new PB.Writer();
            w.int(1, instanceId);
            w.int(2, count);
            w.bool(3, !!useGold);
            w.int(4, hostGid || 0);
            return w.finish();
        },
        facilityDetail: function (instanceId, hostGid) {
            var w = new PB.Writer();
            w.int(1, instanceId);
            w.int(2, hostGid || 0);
            return w.finish();
        }
    };

    // ---------------------------------------------------------------------
    // 3. 回包解码器
    // ---------------------------------------------------------------------
    function decodeItem(m) {
        return { id: PB.int(m, 1), count: PB.int(m, 2), uid: PB.int(m, 6), isLocked: PB.bool(m, 9) };
    }
    function decodeItems(m, field) {
        var arr = PB.list(m, field), out = [];
        for (var i = 0; i < arr.length; i++) { out.push(decodeItem(arr[i])); }
        return out;
    }

    function decodeFeedMachine(fm) {
        if (!fm) { return null; }
        return {
            feedCount: PB.int(fm, 1),
            consumeRate: PB.int(fm, 2),
            remainingSecs: PB.int(fm, 4),
            isOwner: PB.bool(fm, 7),
            status: PB.int(fm, 8)
        };
    }

    function parseAllCells(msg) {
        var ranchIds = [], feedMachines = [], facilities = [], buildingItems = [], readyRegions = [];
        var seenFm = Object.create(null), nowMs = ts();
        PB.list(msg, 3).forEach(function (cell) {
            var regionId = PB.int(cell, 6);
            var status = PB.int(cell, 4);
            var unlockEndTime = PB.int(cell, 10);
            if (regionId > 0 && (status === CELL_STATUS_PENDING_CONFIRM ||
                (status === CELL_STATUS_UNLOCKING && unlockEndTime > 0 && toEpochMs(unlockEndTime) <= nowMs))) {
                addUniqueId(readyRegions, regionId);
            }
        });
        PB.list(msg, 4).forEach(function (info) {
            var instId = PB.int(info, 1);
            facilities.push({
                instanceId: instId,
                facilityId: PB.int(info, 2),
                moduleType: PB.int(info, 3),
                level: PB.int(info, 7),
                state: PB.int(info, 12),
                upgradeState: PB.int(info, 13),
                upgradeEndTime: PB.int(info, 14)
            });
            if (PB.has(info, 20)) {
                var ranchSub = PB.sub(info, 20);
                var ranchInstId = (ranchSub && PB.int(ranchSub, 1)) || instId;
                if (ranchInstId > 0) { addUniqueId(ranchIds, ranchInstId); }
            }
            var fm = decodeFeedMachine(PB.sub(info, 21));
            if (fm && instId > 0 && !seenFm[instId]) {
                seenFm[instId] = true;
                feedMachines.push({ instanceId: instId, feedMachine: fm });
            }
        });
        PB.list(msg, 5).forEach(function (item) {
            buildingItems.push({
                instanceId: PB.int(item, 1),
                facilityId: PB.int(item, 2),
                level: PB.int(item, 3),
                state: 0,
                upgradeState: PB.int(item, 5),
                upgradeEndTime: PB.int(item, 6)
            });
        });
        return {
            ranchIds: ranchIds,
            feedMachines: feedMachines,
            facilities: facilities,
            buildingItems: buildingItems,
            readyRegions: readyRegions
        };
    }

    function decodeMysteryCard(m) {
        return {
            goodsId: PB.int(m, 1), itemId: PB.int(m, 2), quality: PB.int(m, 3),
            count: PB.int(m, 4), currencyId: PB.int(m, 5), unitPrice: PB.int(m, 6),
            discount: PB.int(m, 7), purchased: PB.bool(m, 8), originalPrice: PB.int(m, 9)
        };
    }

    var DEC = {
        allLands: function (bytes) {
            var m = PB.parse(bytes);
            var lands = PB.list(m, 1), out = [], nowMs = ts();
            for (var i = 0; i < lands.length; i++) {
                var lm = lands[i], plant = PB.sub(lm, 10);
                var info = {
                    id: PB.int(lm, 1),
                    unlocked: PB.bool(lm, 2),
                    level: PB.int(lm, 3, null),
                    plant: null
                };
                if (plant) {
                    var phases = PB.list(plant, 4).map(function (p) {
                        return {
                            phase: PB.int(p, 1), beginTime: PB.int(p, 2), phaseId: PB.int(p, 3),
                            dryTime: PB.int(p, 6), weedsTime: PB.int(p, 7), insectTime: PB.int(p, 8)
                        };
                    });
                    var phase = phases.length ? phases[0].phase : 0;
                    var latestBeginMs = 0, matureAtMs = 0;
                    for (var j = 0; j < phases.length; j++) {
                        var entry = phases[j], beginMs = toEpochMs(entry.beginTime);
                        if (beginMs > latestBeginMs && beginMs <= nowMs) {
                            latestBeginMs = beginMs;
                            phase = entry.phase;
                        }
                        if (!matureAtMs && entry.phase === PHASE_MATURE && beginMs > 0) { matureAtMs = beginMs; }
                    }
                    info.plant = {
                        id: PB.int(plant, 1),
                        name: PB.str(plant, 2),
                        phase: phase,
                        phases: phases,
                        matureAtMs: matureAtMs,
                        dryNum: PB.int(plant, 6),
                        weedOwners: PB.intList(plant, 12),
                        insectOwners: PB.intList(plant, 13),
                        fruitNum: PB.int(plant, 11),
                        leftFruitNum: PB.int(plant, 18),
                        growSec: PB.int(plant, 15)
                    };
                }
                out.push(info);
            }
            return { lands: out };
        },
        harvest: function (bytes) {
            var m = PB.parse(bytes);
            return {
                items: decodeItems(m, 2),
                lostItems: decodeItems(m, 3),
                extraItems: decodeItems(m, 6),
                lands: PB.list(m, 1)
            };
        },
        landChange: function (bytes) {
            var m = PB.parse(bytes);
            return { lands: PB.list(m, 1) };
        },
        bag: function (bytes) {
            var m = PB.parse(bytes);
            var bag = PB.sub(m, 1);
            if (!bag) { return { items: [] }; }
            return { items: decodeItems(bag, 1) };
        },
        getBag: function (bytes) {
            var m = PB.parse(bytes);
            return { items: decodeItems(m, 1).concat(decodeItems(m, 2)) };
        },
        mallList: function (bytes) {
            var m = PB.parse(bytes);
            return {
                refreshTime: PB.int(m, 2),
                products: PB.list(m, 1).map(function (p) {
                    return {
                        id: PB.int(p, 1), name: PB.str(p, 2), slotType: PB.int(p, 3),
                        isFree: PB.bool(p, 6), isAvailablePurchase: PB.bool(p, 8),
                        adId: PB.int(p, 17), adOnly: PB.bool(p, 18), isOwned: PB.bool(p, 20)
                    };
                })
            };
        },
        purchase: function (bytes) {
            var m = PB.parse(bytes);
            return { id: PB.int(m, 1), success: PB.has(m, 2) ? PB.bool(m, 2) : null };
        },
        checkCanShare: function (bytes) {
            return { canShare: PB.bool(PB.parse(bytes), 1) };
        },
        claimShare: function (bytes) {
            return { rewards: decodeItems(PB.parse(bytes), 1) };
        },
        activeNPC: function (bytes) {
            var m = PB.parse(bytes);
            return {
                present: PB.bool(m, 1), cards: PB.list(m, 2).map(decodeMysteryCard),
                activeTime: PB.int(m, 3), offlineTime: PB.int(m, 4)
            };
        },
        mysteryBuy: function (bytes) {
            var m = PB.parse(bytes), card = PB.sub(m, 2);
            return { rewards: decodeItems(m, 1), card: card ? decodeMysteryCard(card) : null };
        },
        sell: function (bytes) {
            var m = PB.parse(bytes);
            return { sold: decodeItems(m, 1), got: decodeItems(m, 2) };
        },
        shopProfiles: function (bytes) {
            var m = PB.parse(bytes);
            var profiles = PB.list(m, 1), out = [];
            for (var i = 0; i < profiles.length; i++) {
                out.push({
                    shopId: PB.int(profiles[i], 1),
                    name: PB.str(profiles[i], 2),
                    shopType: PB.int(profiles[i], 3),
                    sceneIds: PB.intList(profiles[i], 4),
                    isRotationShop: PB.bool(profiles[i], 5)
                });
            }
            return { profiles: out };
        },
        shopInfo: function (bytes) {
            var m = PB.parse(bytes);
            var goods = PB.list(m, 1), out = [];
            for (var i = 0; i < goods.length; i++) {
                var g = goods[i];
                out.push({
                    goodsId: PB.int(g, 1),
                    boughtNum: PB.int(g, 2),
                    price: PB.int(g, 3),
                    limitCount: PB.int(g, 4),
                    unlocked: PB.bool(g, 5),
                    itemId: PB.int(g, 6),
                    itemCount: PB.int(g, 7),
                    discountPrice: PB.int(g, 11),
                    discountStart: PB.int(g, 12),
                    discountEnd: PB.int(g, 13)
                });
            }
            return { goods: out };
        },
        buyGoods: function (bytes) {
            var m = PB.parse(bytes);
            return { getItems: decodeItems(m, 2), costItems: decodeItems(m, 3) };
        },
        taskInfo: function (bytes) {
            var m = PB.parse(bytes);
            var ti = PB.sub(m, 1);
            if (!ti) { return { tasks: [], actives: [] }; }
            var tasks = [], seenIds = Object.create(null), i;
            var groups = [PB.list(ti, 1), PB.list(ti, 2), PB.list(ti, 3)];
            for (var gi = 0; gi < groups.length; gi++) {
                for (i = 0; i < groups[gi].length; i++) {
                    var t = groups[gi][i];
                    var tid = PB.int(t, 1);
                    if (tid > 0) {
                        if (seenIds[tid]) { continue; }
                        seenIds[tid] = true;
                    }
                    tasks.push({
                        id: tid,
                        progress: PB.int(t, 2),
                        claimed: PB.bool(t, 3),
                        unlocked: PB.bool(t, 4),
                        totalProgress: PB.int(t, 6),
                        taskType: PB.int(t, 10),
                        group: PB.int(t, 11),
                        desc: PB.str(t, 9)
                    });
                }
            }
            var actives = [];
            var am = PB.list(ti, 4);
            for (i = 0; i < am.length; i++) {
                var a = am[i];
                var rewards = PB.list(a, 3), rs = [];
                for (var j = 0; j < rewards.length; j++) {
                    rs.push({
                        pointId: PB.int(rewards[j], 1),
                        needProgress: PB.int(rewards[j], 2),
                        status: PB.int(rewards[j], 3)
                    });
                }
                actives.push({ type: PB.int(a, 1), progress: PB.int(a, 2), rewards: rs });
            }
            return { tasks: tasks, actives: actives };
        },
        taskClaim: function (bytes) {
            var m = PB.parse(bytes);
            return { items: decodeItems(m, 1), compensated: decodeItems(m, 3) };
        },
        ranchDetail: function (bytes) {
            var m = PB.parse(bytes);
            var ranches = PB.list(m, 1), out = [];
            for (var i = 0; i < ranches.length; i++) {
                var r = ranches[i];
                var animals = [], am = PB.list(r, 4);
                for (var a = 0; a < am.length; a++) {
                    var an = am[a];
                    var mut = PB.sub(an, 30);
                    animals.push({
                        ranchInstId: PB.int(an, 1),
                        slotIndex: PB.int(an, 2),
                        animalInstId: PB.int(an, 3),
                        animalId: PB.int(an, 4),
                        stage: PB.int(an, 5),
                        produceCount: PB.int(an, 6),
                        canHarvest: PB.bool(an, 7),
                        growReadyAtMs: PB.int(an, 10),
                        produceReadyAtMs: PB.int(an, 11),
                        grassBlocked: PB.bool(an, 12),
                        infantReadyAtMs: PB.int(an, 14),
                        producing: PB.bool(an, 15),
                        canDeliver: PB.bool(an, 16),
                        deliveringUntilMs: PB.int(an, 17),
                        canFeed: PB.bool(an, 18),
                        matureReadyAtMs: PB.int(an, 25),
                        strokable: mut ? PB.bool(mut, 8) : false,
                        strokedGids: mut ? PB.intList(mut, 9) : []
                    });
                }
                var shelves = [], sm = PB.list(r, 7);
                for (var sIdx = 0; sIdx < sm.length; sIdx++) {
                    var sh = sm[sIdx];
                    shelves.push({
                        slotIndex: PB.int(sh, 1),
                        totalRemain: PB.int(sh, 3),
                        canCollect: PB.bool(sh, 4)
                    });
                }
                var hazards = [], hm = PB.list(r, 8);
                for (var h = 0; h < hm.length; h++) {
                    hazards.push({
                        hazardId: PB.int(hm[h], 1),
                        owner: PB.int(hm[h], 2),
                        hazardType: PB.int(hm[h], 3)
                    });
                }
                var grass = PB.sub(r, 5);
                out.push({
                    ranchInstId: PB.int(r, 1),
                    capacity: PB.int(r, 2),
                    animalCount: PB.int(r, 3),
                    animals: animals,
                    grassAmount: grass ? PB.int(grass, 1) : 0,
                    grassEmptyAtMs: grass ? PB.int(grass, 2) : 0,
                    husbandryType: PB.int(r, 6),
                    shelves: shelves,
                    hazards: hazards
                });
            }
            return { ranches: out, interval: PB.int(m, 2) };
        },
        placeAnimal: function (bytes) {
            var m = PB.parse(bytes);
            // Both bundled clients use tag 3; accept tag 2 in the alternate schema too.
            var ops = PB.list(m, 3);
            if (!ops.length) { ops = PB.list(m, 2); }
            return {
                ranches: DEC.ranchDetail(bytes).ranches,
                opResults: ops.map(function (op) { return { ranchInstId: PB.int(op, 1) }; })
            };
        },
        ranchChange: function (bytes) {
            var m = PB.parse(bytes);
            return {
                ranches: DEC.ranchDetail(PB.toBytes(bytes)).ranches,
                opResultCount: PB.list(m, 2).length + PB.list(m, 5).length + PB.list(m, 3).length
            };
        },
        addFeed: function (bytes) {
            var m = PB.parse(bytes);
            var d = PB.sub(m, 1);
            return {
                feedCount: d ? PB.int(d, 1) : 0,
                status: d ? PB.int(d, 8) : 0,
                consumed: decodeItems(m, 2)
            };
        },
        facilityDetail: function (bytes) {
            var m = PB.parse(bytes);
            var info = PB.sub(m, 1);
            if (!info) { return { feedMachine: null }; }
            return {
                instanceId: PB.int(info, 1),
                level: PB.int(info, 7),
                facilityId: PB.int(info, 8),
                feedMachine: decodeFeedMachine(PB.sub(info, 21))
            };
        },
        buildingList: function (bytes) {
            var m = PB.parse(bytes);
            var items = PB.list(m, 1), out = [];
            for (var i = 0; i < items.length; i++) {
                out.push({
                    instId: PB.int(items[i], 1),
                    facilityId: PB.int(items[i], 2),
                    level: PB.int(items[i], 3)
                });
            }
            return { items: out };
        }
    };

    // ---------------------------------------------------------------------
    // 4. System.register 抓钩（Phase 1）
    // ---------------------------------------------------------------------
    var state = {
        booted: false,
        bootedAt: 0,
        lastBridgeChannel: '',
        modules: {},
        moduleIds: [],
        systemWrapped: false,
        netControl: null,
        netControlSource: '',
        sniffedNetControl: null,
        oops: null,
        smc: null,
        itemManager: null,
        taskManager: null,
        friendManager: null,
        ranchDataHelper: null,
        ranchPollHelper: null,
        animalSyncHelper: null,
        grassMachineSyncHelper: null,
        gamepb: null,
        corepb: null,
        gatepb: null,
        mygamepb: null,
        methodNames: null,
        mcboot: { animal: false, homestead: false, index: false, services: {} },
        wxSocket: false,
        wssHost: '',
        running: false,
        busy: false,
        roundChanges: null,
        loopTimer: null,
        runTimer: null,
        consecutiveErrors: 0,
        tripped: false,
        lastRunAt: 0,
        nextRunAt: 0,
        nextRunReason: '',
        nextHarvestAt: 0,
        nextHarvestReason: '',
        harvestScheduleKnown: false,
        farmNextAt: 0,
        ranchNextAt: 0,
        latestLands: [],
        latestRanches: [],
        pendingDueAt: 0,
        lastSummary: '',
        hostGid: 0,
        ranchInstIds: [],
        animalConfigHelper: null,
        mcConfigEnumDef: null,
        pastureWorld: null,
        dogManager: null,
        plantIndex: null,
        plantSingleMode: false,
        lastShareClaimDay: '',
        cfg: null,
        lastDiag: null,
        cycleCount: 0
    };

    var MOD_OOPS = 'chunks:///_virtual/Oops.ts';
    var MOD_NETCONTROL = 'chunks:///_virtual/NetControl.ts';
    var MOD_NETNODE = 'chunks:///_virtual/NetNode.ts';
    var MOD_MYGAMEPB = 'chunks:///_virtual/mygamepb.ts';
    var MOD_METHODNAME = 'chunks:///_virtual/ServiceMethodName.ts';
    var MOD_SMC = 'chunks:///_virtual/SingletonModuleComp.ts';
    var MOD_ITEM_MANAGER = 'chunks:///_virtual/ItemManager.ts';
    var MOD_FRIEND_MANAGER = 'chunks:///_virtual/FriendManager.ts';
    var MOD_TASK_MANAGER = 'chunks:///_virtual/TaskManager.ts';
    var MOD_RANCH_DATA = 'chunks:///_virtual/RanchDataHelper.ts';
    var MOD_RANCH_POLL = 'chunks:///_virtual/RanchPollHelper.ts';
    var MOD_ANIMAL_SYNC = 'chunks:///_virtual/AnimalSyncHelper.ts';
    var MOD_GRASS_MACHINE_SYNC = 'chunks:///_virtual/GrassMachineSyncHelper.ts';
    var MOD_MC_ANIMAL = 'chunks:///_virtual/animal.ts';
    var MOD_MC_HOMESTEAD = 'chunks:///_virtual/homestead.ts';
    var MOD_MC_INDEX = 'chunks:///_virtual/index.ts';
    var MOD_MC_ANIMAL_CONFIG = 'chunks:///_virtual/MCAnimalConfigHelper.ts';
    var MOD_MC_CONFIG_ENUM = 'chunks:///_virtual/mcConfigEnumDef.ts';
    var MOD_PASTURE_WORLD = 'chunks:///_virtual/PastureWorld.ts';
    var MOD_DOG_MANAGER = 'chunks:///_virtual/DogManager.ts';

    function gidFromSelfModel(owner) {
        var model = owner && owner.selfModel;
        var gid = model && Number(model.gid);
        return gid > 10000 ? gid : 0;
    }

    function captureHostGid(ns) {
        if (state.hostGid || !ns) { return; }
        try {
            var gid = gidFromSelfModel(ns) || gidFromSelfModel(ns.GlobalData) || gidFromSelfModel(ns.default);
            if (gid) {
                state.hostGid = gid;
                log('已从 selfModel 获取自己的 GID（用于牧场归属）');
            }
        } catch (e) { }
    }

    function resolveHostGid() {
        for (var i = 0; !state.hostGid && i < state.moduleIds.length; i++) {
            captureHostGid(state.modules[state.moduleIds[i]]);
        }
        return state.hostGid;
    }

    function rememberModule(id, ns) {
        if (!id || typeof id !== 'string') { return; }
        if (!state.modules[id]) { state.moduleIds.push(id); }
        state.modules[id] = ns;
        if (id === MOD_MC_ANIMAL_CONFIG && ns.MCAnimalConfigHelper) {
            state.animalConfigHelper = ns.MCAnimalConfigHelper;
        }
        if (id === MOD_MC_CONFIG_ENUM) { state.mcConfigEnumDef = ns; }
        captureHostGid(ns);
        try { afterModuleCaptured(id, ns); } catch (e) { }
    }

    function afterModuleCaptured(id, ns) {
        if (id === MOD_OOPS) {
            if (ns.oops) { state.oops = ns.oops; }
            if (ns.oops && ns.oops.netWebSocket && !state.netControl) {
                setNetControl(ns.oops.netWebSocket, 'oops.netWebSocket');
            }
        } else if (id === MOD_MYGAMEPB) {
            if (ns.gamepb) { state.gamepb = ns.gamepb; }
            if (ns.corepb) { state.corepb = ns.corepb; }
            if (ns.gatepb) { state.gatepb = ns.gatepb; }
            state.mygamepb = ns;
        } else if (id === MOD_METHODNAME) {
            state.methodNames = ns;
        } else if (id === MOD_SMC && ns.smc) {
            state.smc = ns.smc;
        } else if (id === MOD_ITEM_MANAGER && ns.ItemManager) {
            state.itemManager = ns.ItemManager;
        } else if (id === MOD_TASK_MANAGER && ns.TaskManager) {
            state.taskManager = ns.TaskManager;
        } else if (id === MOD_FRIEND_MANAGER) {
            state.friendManager = ns.FriendManager || ns.default;
        } else if (id === MOD_RANCH_DATA && ns.RanchDataHelper) {
            state.ranchDataHelper = ns.RanchDataHelper;
        } else if (id === MOD_RANCH_POLL && ns.RanchPollHelper) {
            state.ranchPollHelper = ns.RanchPollHelper;
        } else if (id === MOD_ANIMAL_SYNC && ns.AnimalSyncHelper) {
            state.animalSyncHelper = ns.AnimalSyncHelper;
        } else if (id === MOD_GRASS_MACHINE_SYNC && ns.GrassMachineSyncHelper) {
            state.grassMachineSyncHelper = ns.GrassMachineSyncHelper;
        } else if (id === MOD_PASTURE_WORLD && (ns.PastureWorld || ns.default)) {
            state.pastureWorld = ns.PastureWorld || ns.default;
        } else if (id === MOD_DOG_MANAGER && (ns.DogManager || ns.default)) {
            state.dogManager = ns.DogManager || ns.default;
        } else if (id === MOD_NETCONTROL && ns.NetControl) {
            patchNetControlClass(ns.NetControl);
        } else if (id === MOD_NETNODE && ns.NetNode) {
            patchNetNodeClass(ns.NetNode);
        } else if (id === MOD_MC_ANIMAL) {
            state.mcboot.animal = true;
        } else if (id === MOD_MC_HOMESTEAD) {
            state.mcboot.homestead = true;
        } else if (id === MOD_MC_INDEX) {
            state.mcboot.index = true;
            for (var k in ns) {
                if (Object.prototype.hasOwnProperty.call(ns, k)) {
                    var v = ns[k];
                    if (v && typeof v === 'object' && typeof v.rpc !== 'undefined') {
                        state.mcboot.services[k] = v;
                    }
                }
            }
        }
        // 任意模块都可能带 netWebSocket 引用
        if (!state.netControl) {
            if (ns && ns.netWebSocket && typeof ns.netWebSocket.sendMsg === 'function') {
                setNetControl(ns.netWebSocket, 'module:' + id);
            } else if (ns && ns.oops && ns.oops.netWebSocket) {
                setNetControl(ns.oops.netWebSocket, 'module.oops:' + id);
            }
        }
    }

    function setNetControl(nc, source) {
        if (!nc || typeof nc.sendMsg !== 'function') { return; }
        if (state.netControl === nc) { return; }
        state.netControl = nc;
        state.netControlSource = source || 'unknown';
        try { log('已捕获 NetControl 通道（' + state.netControlSource + '）'); } catch (e) { }
        emit({ type: 'capture', what: 'NetControl', source: state.netControlSource, ts: ts() });
    }

    function patchNetControlClass(cls) {
        try {
            var proto = cls && cls.prototype;
            if (!proto || proto.__qqfarmPatched) { return; }
            proto.__qqfarmPatched = true;
            var origSendMsg = proto.sendMsg;
            if (typeof origSendMsg === 'function') {
                proto.sendMsg = function (payload, method, cb, service) {
                    try {
                        if (!state.netControl) { setNetControl(this, 'prototype.sendMsg'); }
                        sniffRequest(payload, method, service);
                    } catch (e) { }
                    return origSendMsg.apply(this, arguments);
                };
            }
            var origConnect = proto.connect;
            if (typeof origConnect === 'function') {
                proto.connect = function () {
                    try { if (!state.netControl) { setNetControl(this, 'prototype.connect'); } } catch (e) { }
                    return origConnect.apply(this, arguments);
                };
            }
        } catch (e) { }
    }

    function patchNetNodeClass(cls) {
        try {
            var proto = cls && cls.prototype;
            if (!proto || proto.__qqfarmPatched) { return; }
            proto.__qqfarmPatched = true;
            var origSend = proto.send;
            if (typeof origSend === 'function') {
                proto.send = function (payload, method, cb, service) {
                    try { sniffRequest(payload, method, service); } catch (e) { }
                    return origSend.apply(this, arguments);
                };
            }
        } catch (e) { }
    }

    /** 只读旁路：从宿主自身请求里推断自己的 gid 与牧场实例 ID（不做任何改写）。 */
    var GID_METHODS = { Harvest: 2, Farming: 2, WaterLand: 2, WeedOut: 2, Insecticide: 2, GetRanchDetail: 1, CleanAllRanch: 1, TriggerProduce: 1, AddFeed: 4 };
    function sniffRequest(payload, method, service) {
        try {
            if (!method || !GID_METHODS[method]) { return; }
            var bytes = PB.toBytes(payload);
            if (!bytes || !bytes.length) { return; }
            var m = PB.parse(bytes);
            var gid = PB.int(m, GID_METHODS[method], 0);
            // Never infer ownership from a visit or merge another player's ranch IDs.
            if ((method === 'Harvest' && PB.int(m, 5) === 2) ||
                (gid && state.hostGid && gid !== state.hostGid)) { return; }
            if (gid > 10000 && gid !== state.hostGid) {
                state.hostGid = gid;
                log('已从宿主请求推断自己的 GID（用于牧场归属）');
            }
            if (method === 'GetRanchDetail' || method === 'CleanAllRanch') {
                var ids = PB.intList(m, 2);
                if (ids.length) { mergeRanchIds(ids); }
            }
        } catch (e) { }
    }

    function mergeRanchIds(ids) {
        for (var i = 0; i < ids.length; i++) {
            if (ids[i] && state.ranchInstIds.indexOf(ids[i]) < 0) { state.ranchInstIds.push(ids[i]); }
        }
    }

    function wrapRegisterFn(origFn) {
        if (typeof origFn !== 'function' || origFn.__qqfarmWrapped) { return origFn; }
        var w = function (id, deps, declare) {
            if (typeof id === 'string' && typeof declare === 'function' && !declare.__qqfarmDeclared) {
                var ns = state.modules[id] || {};
                var wrappedDeclare = function (exportFn, ctx) {
                    var wrappedExport = function (name, value) {
                        try {
                            if (typeof name === 'string') {
                                ns[name] = value;
                            } else if (name && typeof name === 'object') {
                                var keys = Object.keys(name);
                                for (var i = 0; i < keys.length; i++) { ns[keys[i]] = name[keys[i]]; }
                            }
                            rememberModule(id, ns);
                        } catch (e) { }
                        return exportFn.apply(this, arguments);
                    };
                    var result = declare.call(this, wrappedExport, ctx);
                    wrapResult(id, ns, result);
                    return result;
                };
                // named-register may forward the same declaration to the wrapped base register.
                wrappedDeclare.__qqfarmDeclared = true;
                var args = Array.prototype.slice.call(arguments);
                args[2] = wrappedDeclare;
                return origFn.apply(this, args);
            }
            if (typeof id === 'string' && declare && typeof declare === 'object' && !declare.__qqfarmDeclared) {
                try {
                    var objNs = state.modules[id] || {};
                    declare.__qqfarmDeclared = true;
                    rememberModule(id, objNs);
                    wrapResult(id, objNs, declare);
                } catch (e) { }
            }
            return origFn.apply(this, arguments);
        };
        w.__qqfarmWrapped = true;
        return w;
    }

    function wrapSystem(sys) {
        if (!sys || typeof sys.register !== 'function') { return; }
        if (Object.prototype.hasOwnProperty.call(sys, 'register')) {
            var wrapped = wrapRegisterFn(sys.register);
            if (sys.register !== wrapped) { sys.register = wrapped; }
            if (sys.register === wrapped) { state.systemWrapped = true; }
            return;
        }
        var proto = (sys.constructor && sys.constructor.prototype) || Object.getPrototypeOf(sys);
        if (!proto || proto.register !== sys.register) { proto = Object.getPrototypeOf(sys); }
        if (!proto || typeof proto.register !== 'function') { return; }
        if (!Object.prototype.hasOwnProperty.call(proto, '__qqfarmProtoHooked')) {
            var current = wrapRegisterFn(proto.register);
            // Keep register on the prototype so late plugins can replace it without being shadowed.
            Object.defineProperty(proto, 'register', {
                configurable: true,
                enumerable: false,
                get: function () { return current; },
                set: function (fn) { current = wrapRegisterFn(fn); }
            });
            Object.defineProperty(proto, '__qqfarmProtoHooked', { configurable: true, value: true });
        }
        state.systemWrapped = true;
    }

    function wrapResult(id, ns, result) {
        try {
            if (!result) { return; }
            if (typeof result.execute === 'function' && !result.__qqfarmExec) {
                result.__qqfarmExec = true;
                var origExec = result.execute;
                result.execute = function () {
                    var r = origExec.apply(this, arguments);
                    try { rememberModule(id, ns); } catch (e) { }
                    return r;
                };
            }
        } catch (e) { }
    }

    function installSystemHook() {
        try {
            if (G.System && typeof G.System.register === 'function') { wrapSystem(G.System); }
        } catch (e) { }
        try {
            var sys = G.System;
            var desc = Object.getOwnPropertyDescriptor(G, 'System');
            if (!desc || desc.configurable) {
                var holder = sys;
                Object.defineProperty(G, 'System', {
                    configurable: true,
                    enumerable: false,
                    get: function () { return holder; },
                    set: function (v) {
                        holder = v;
                        try { wrapSystem(v); } catch (e) { }
                    }
                });
            }
        } catch (e) { }
        // 轮询兜底（60 秒）
        var tries = 0;
        try {
            var timer = setInterval(function () {
                tries++;
                try {
                    if (G.System && !state.systemWrapped) { wrapSystem(G.System); }
                } catch (e) { }
                if (tries > 600 || state.systemWrapped) { clearInterval(timer); }
            }, 100);
        } catch (e) { }
    }

    // Runtime only: never write the game's saved sound preferences.
    state.headlessMuted = !!G.__qqFarmHeadlessMute;
    var audioRecords = new WeakMap();
    var audioRefs = [];
    var weakAudio = typeof WeakRef === 'function';

    function visitAudio(apply) {
        audioRefs = audioRefs.filter(function (ref) {
            var ctx = weakAudio ? ref.deref() : ref;
            var record = ctx && audioRecords.get(ctx);
            if (!record) return false;
            if (apply) { try { record(); } catch (_) {} }
            return true;
        });
    }

    function rememberAudio(ctx, apply) {
        audioRecords.set(ctx, apply);
        if (audioRefs.length >= 256) {
            visitAudio(false);
            if (!weakAudio && audioRefs.length >= 256) audioRefs.shift();
        }
        audioRefs.push(weakAudio ? new WeakRef(ctx) : ctx);
        if (state.headlessMuted) apply();
    }

    function replaceAudioMethod(obj, key, make) {
        try {
            var original = obj[key];
            if (typeof original !== 'function' || original.__qqFarmAudioWrapped) return false;
            var wrapped = make(original);
            wrapped.__qqFarmAudioWrapped = true;
            var desc = Object.getOwnPropertyDescriptor(obj, key);
            if (desc && !desc.configurable) obj[key] = wrapped;
            else Object.defineProperty(obj, key, { configurable: true, writable: true,
                enumerable: !!(desc && desc.enumerable), value: wrapped });
            return obj[key] === wrapped;
        } catch (_) { return false; }
    }

    function forgetOn(ctx, method) {
        replaceAudioMethod(ctx, method, function (original) {
            return function () {
                audioRecords.delete(ctx);
                visitAudio(false);
                return original.apply(this, arguments);
            };
        });
    }

    function trackInner(ctx) {
        var desc, owner = ctx;
        while (owner && !desc) {
            desc = Object.getOwnPropertyDescriptor(owner, 'volume');
            owner = Object.getPrototypeOf(owner);
        }
        function clamp(value) {
            value = Number(value);
            return isFinite(value) ? Math.min(1, Math.max(0, value)) : 1;
        }
        var logical = 1;
        try { logical = clamp(desc && desc.get ? desc.get.call(ctx) : ctx.volume); } catch (_) {}
        var raw = logical, intercepted = false, playing = false;
        function apply() {
            raw = state.headlessMuted ? 0 : logical;
            try {
                if (desc && desc.set) desc.set.call(ctx, raw);
                else if (!intercepted) ctx.volume = raw;
            } catch (_) {}
        }
        try {
            Object.defineProperty(ctx, 'volume', {
                configurable: true, enumerable: !desc || desc.enumerable,
                get: function () { return playing && !(desc && desc.set) ? raw : logical; },
                set: function (value) { logical = clamp(value); apply(); }
            });
            intercepted = true;
        } catch (_) {}
        replaceAudioMethod(ctx, 'play', function (original) {
            return function () {
                if (state.headlessMuted) apply();
                playing = true;
                try { return original.apply(this, arguments); }
                finally { playing = false; }
            };
        });
        forgetOn(ctx, 'destroy');
        rememberAudio(ctx, apply);
    }

    function trackWeb(ctx) {
        var gain, destination;
        try {
            destination = ctx.destination;
            gain = ctx.createGain();
            gain.gain.value = state.headlessMuted ? 0 : 1;
            gain.connect(destination);
            Object.defineProperty(ctx, 'destination', { configurable: true, value: gain });
        } catch (_) {
            try { if (gain) gain.disconnect(); } catch (_) {}
            gain = null;
        }
        forgetOn(ctx, 'close');
        if (gain) {
            rememberAudio(ctx, function () { gain.gain.value = state.headlessMuted ? 0 : 1; });
            return;
        }
        if (typeof ctx.suspend !== 'function' || typeof ctx.resume !== 'function') return;
        var resume = ctx.resume, suspended = false, pending = false;
        replaceAudioMethod(ctx, 'resume', function (original) {
            return function () {
                if (!state.headlessMuted) return original.apply(this, arguments);
                pending = true;
                return Promise.resolve();
            };
        });
        rememberAudio(ctx, function () {
            var result;
            if (state.headlessMuted && !suspended) {
                pending = ctx.state !== 'suspended';
                suspended = true;
                result = ctx.suspend();
            } else if (!state.headlessMuted && suspended) {
                suspended = false;
                if (pending) result = resume.call(ctx);
            }
            if (result && result.catch) result.catch(function () {});
        });
    }

    function audioFactory(track, constructor) {
        return function (original) {
            function wrapped() {
                var ctx = constructor && new.target ? Reflect.construct(original, arguments,
                    new.target === wrapped ? original : new.target) : original.apply(this, arguments);
                try { if (ctx && !audioRecords.has(ctx)) track(ctx); } catch (_) {}
                return ctx;
            }
            if (constructor) {
                wrapped.prototype = original.prototype;
                Object.setPrototypeOf(wrapped, original);
            }
            return wrapped;
        };
    }

    function hookAudioApis() {
        [G, G.window, G.__TT__GLOBAL__].forEach(function (root) {
            if (!root) return;
            ['wx', 'qq'].forEach(function (name) {
                try {
                    var host = root[name];
                    if (!host) return;
                    replaceAudioMethod(host, 'createInnerAudioContext', audioFactory(trackInner));
                    replaceAudioMethod(host, 'createWebAudioContext', audioFactory(trackWeb));
                } catch (_) {}
            });
        });
        replaceAudioMethod(G, 'AudioContext', audioFactory(trackWeb, true));
        replaceAudioMethod(G, 'webkitAudioContext', audioFactory(trackWeb, true));
    }

    function setHeadlessMute(muted) {
        state.headlessMuted = !!muted;
        G.__qqFarmHeadlessMute = state.headlessMuted;
        visitAudio(true);
        return state.headlessMuted;
    }

    function hookWxSocket() {
        var names = ['wx', 'qq'];
        for (var i = 0; i < names.length; i++) {
            try {
                var api = G[names[i]];
                if (!api || typeof api.connectSocket !== 'function' || api.__qqfarmHooked) { continue; }
                api.connectSocket = wrapConnectSocket(api.connectSocket);
                api.__qqfarmHooked = true;
            } catch (e) { }
        }

        function wrapConnectSocket(orig) {
            return function (opts) {
                try {
                    state.wxSocket = true;
                    if (opts && typeof opts.url === 'string') {
                        var m = /^(wss?:\/\/[^\/]+)/i.exec(opts.url);
                        if (m) { state.wssHost = m[1]; }
                    }
                    emit({ type: 'capture', what: 'connectSocket', host: state.wssHost, ts: ts() });
                } catch (e) { }
                return orig.apply(this, arguments);
            };
        }
    }

    // ---------------------------------------------------------------------
    // 5. 配置
    // ---------------------------------------------------------------------
    var DEFAULT_CFG = {
        enabled: true,
        intervalMin: 10,
        smartSchedule: true,
        notifyOnHarvest: true,
        autoRefreshUi: true,
        jitterPct: 20,
        farm: { harvest: true, removeDead: true, care: true, plant: true, sell: false, dailyTask: true, petTravel: true },
        ranch: { enabled: true, harvest: true, place: true, feed: true, cleanStroke: true, upgrade: true, dailyTask: true },
        activityMonitor: false,
        welfare: { mallDailyFree: true, dailyShare: true, mysteryShop: true, rareShop: true, autoActivity: true, claimMail: true },
        friend: { steal: false },
        plantStrategy: 'bag',
        seedId: 0,
        delayMin: 800,
        delayMax: 1800,
        errorThreshold: 5,
        maxStrokes: 8,
        addFeedCount: 10,
        rpcTimeoutMs: 15000
    };

    function mergeCfg(base, patch) {
        var out = {};
        for (var k in base) {
            if (!Object.prototype.hasOwnProperty.call(base, k)) { continue; }
            if (base[k] && typeof base[k] === 'object' && !Array.isArray(base[k])) {
                out[k] = mergeCfg(base[k], (patch && patch[k]) || {});
            } else {
                out[k] = (patch && patch[k] !== undefined && patch[k] !== null) ? patch[k] : base[k];
            }
        }
        if (patch) {
            for (var k2 in patch) {
                if (Object.prototype.hasOwnProperty.call(patch, k2) && out[k2] === undefined) { out[k2] = patch[k2]; }
            }
        }
        return out;
    }

    state.cfg = mergeCfg(DEFAULT_CFG, {});

    // ---------------------------------------------------------------------
    // 6. 工具
    // ---------------------------------------------------------------------
    function randInt(a, b) {
        a = Number(a) || 0; b = Number(b) || 0;
        if (b <= a) { return Math.max(0, a); }
        return a + Math.floor(Math.random() * (b - a + 1));
    }
    function sleep(ms) {
        ms = Math.max(0, Number(ms) || 0);
        return new Promise(function (res) {
            try { setTimeout(res, ms); } catch (e) { res(); }
        });
    }
    function awaitPromise(promise, timeoutMs) {
        if (!promise || typeof promise.then !== 'function') { return Promise.resolve(promise); }
        return new Promise(function (resolve) {
            var settled = false;
            var timer = null;
            function done(val) {
                if (settled) { return; }
                settled = true;
                if (timer !== null) { try { clearTimeout(timer); } catch (e) { } }
                resolve(val);
            }
            try {
                timer = setTimeout(function () { done(null); }, timeoutMs || 8000);
            } catch (e) { }
            promise.then(
                function (v) { done(v); },
                function () { done(null); }
            );
        });
    }
    /** 迷你 co：让编排代码可以用 generator 顺序执行 Promise */
    function co(genFn) {
        return new Promise(function (resolve) {
            var it;
            try { it = genFn(); } catch (e) { resolve({ failed: true, error: e }); return; }
            function step(method, arg) {
                var r;
                try { r = it[method](arg); } catch (e) { resolve({ failed: true, error: e }); return; }
                if (r.done) { resolve(r.value); return; }
                var v = r.value;
                // 支持“生成器委托”：yield 一个生成器时自动执行完再回填结果
                if (v && typeof v.next === 'function' && typeof v.throw === 'function') {
                    co(function () { return v; }).then(
                        function (x) { step('next', x); },
                        function (e) { step('throw', e); }
                    );
                    return;
                }
                Promise.resolve(v).then(function (x) { step('next', x); },
                    function (e) { step('throw', e); });
            }
            step('next', undefined);
        });
    }

    // ---------------------------------------------------------------------
    // 7. RPC 层（复用游戏自身连接 / 加密 / 序号）
    // ---------------------------------------------------------------------
    function getNetControl() {
        if (state.netControl && typeof state.netControl.sendMsg === 'function') { return state.netControl; }
        try {
            var oopsNs = state.modules[MOD_OOPS];
            if (oopsNs && oopsNs.oops && oopsNs.oops.netWebSocket) {
                setNetControl(oopsNs.oops.netWebSocket, 'oops.netWebSocket');
            }
            if (!state.netControl) {
                for (var i = 0; i < state.moduleIds.length; i++) {
                    var ns = state.modules[state.moduleIds[i]];
                    if (ns && ns.netWebSocket && typeof ns.netWebSocket.sendMsg === 'function') {
                        setNetControl(ns.netWebSocket, 'scan:' + state.moduleIds[i]);
                        break;
                    }
                }
            }
        } catch (e) { }
        return state.netControl;
    }

    function getNetChannel(nc) {
        try {
            var channels = nc && nc._channels;
            if (channels) {
                return (typeof channels.get === 'function' ? channels.get(0) : channels[0]) || null;
            }
        } catch (e) { }
        return null;
    }

    function netReady() {
        var nc = getNetControl();
        if (!nc) { return false; }
        try {
            if (typeof nc.isNetWorking === 'function' && !nc.isNetWorking(0)) { return false; }
            if (nc._channels) {
                var ch = getNetChannel(nc);
                if (!ch) { return false; }
                var socket = ch._socket;
                if (socket && typeof socket.readyState === 'number' && socket.readyState !== 1) { return false; }
            }
            return true;
        } catch (e) { return false; }
    }

    function rpc(service, method, payload, decoder, label) {
        var cfg = state.cfg;
        return new Promise(function (resolve) {
            var nc = getNetControl();
            var settled = false;
            var timer = null;
            function done(v) { if (settled) { return; } settled = true; if (timer !== null) { clearTimeout(timer); } resolve(v); }
            if (!netReady()) {
                done({ ok: false, error: '网络未就绪（游戏未登录完成或连接未建立）', label: label, notReady: true });
                return;
            }
            var ch = getNetChannel(nc);
            var seqBefore = (ch && typeof ch.clientSeq === 'number') ? ch.clientSeq : null;
            try {
                timer = setTimeout(function () { done({ ok: false, error: '请求超时', label: label }); }, cfg.rpcTimeoutMs || 15000);
            } catch (e) { }
            var cb = function (msg) {
                if (settled) { return; }
                try {
                    var meta = msg && msg.meta;
                    var code = meta ? Number(meta.error_code || 0) : 0;
                    var errMsg = meta ? String(meta.error_message || '') : '';
                    if (code !== 0) {
                        done({ ok: false, code: code, error: errMsg || ('服务器错误码 ' + code), label: label });
                        return;
                    }
                    var body = PB.toBytes(msg && msg.body);
                    var data = null;
                    if (decoder && body && body.length) { data = decoder(body); }
                    done({ ok: true, code: 0, data: data, bytes: body, label: label });
                } catch (e) {
                    done({ ok: false, error: '回包解析失败: ' + (e && e.message ? e.message : e), label: label });
                }
            };
            var ret;
            try {
                ret = nc.sendMsg(payload, method, cb, service);
            } catch (e) {
                done({ ok: false, error: '发送异常: ' + (e && e.message ? e.message : e), label: label });
                return;
            }
            if (settled) { return; }
            // 游戏发送成功后也会返回 false；序列号递增表明数据包已发送。
            if (seqBefore !== null && !(ch.clientSeq > seqBefore) && ret === false) {
                done({ ok: false, error: '网络发送未成功（连接未就绪或服务器暂不可用）', label: label, notReady: true });
            }
        });
    }

    /** 封装单个业务动作：随机延迟 + 统一成功/失败上报 */
    function* act(label, service, method, payload, decoder) {
        if (state.tripped) { return { ok: false, skipped: true }; }
        var cfg = state.cfg;
        yield sleep(randInt(cfg.delayMin, cfg.delayMax));
        if (state.tripped) { return { ok: false, skipped: true }; }
        var r = yield rpc(service, method, payload, decoder, label);
        if (r && r.ok) {
            noteOk();
            markRoundChange(method);
        } else { noteError(label, r); }
        return r || { ok: false };
    }

    function noteOk() {
        state.consecutiveErrors = 0;
        state.tripped = false;
    }

    function noteError(label, r) {
        state.consecutiveErrors++;
        var msg = (r && (r.error || r.message)) || '未知错误';
        warn(label + ' 失败：' + msg);
        var cfg = state.cfg;
        if (!state.tripped && state.consecutiveErrors >= (cfg.errorThreshold || 5)) {
            state.tripped = true;
            warn('连续错误达到 ' + state.consecutiveErrors + ' 次，已自动暂停巡检（熔断保护）');
            stopLoop('熔断暂停');
        }
    }

    var SVC = {
        plant: 'gamepb.plantpb.PlantService',
        item: 'gamepb.itempb.ItemService',
        shop: 'gamepb.shoppb.ShopService',
        task: 'gamepb.taskpb.TaskService',
        animal: 'gamepb.animalpb.AnimalService',
        ranch: 'gamepb.animalpb.RanchService',
        homestead: 'gamepb.homesteadpb.HomesteadService',
        feedMachine: 'gamepb.homesteadpb.FeedMachineService',
        mall: 'gamepb.mallpb.MallService',
        share: 'gamepb.sharepb.ShareService',
        email: 'gamepb.emailpb.EmailService',
        friend: 'gamepb.friendpb.FriendService',
        visit: 'gamepb.visitpb.VisitService',
        mysteryShop: 'gamepb.mysteryshoppb.MysteryShopService',
        activity: 'gamepb.activitypb.ActivityService',
        travel: 'gamepb.travelpb.TravelService',
        dog: 'gamepb.dogpb.DogService',
        cardBook: 'gamepb.cardbookpb.CardBookService'
    };

    function newRoundChanges() {
        return { farmLandsChanged: false, bagChanged: false, taskChanged: false, ranchChanged: false, feedMachineIds: [] };
    }

    // Only called for confirmed writes. Read-only actions also pass through act().
    var MUTATION_FLAGS = {
        Harvest: ['farmLandsChanged', 'bagChanged', 'taskChanged'],
        RemovePlant: ['farmLandsChanged', 'taskChanged'],
        WaterLand: ['farmLandsChanged', 'taskChanged'],
        WeedOut: ['farmLandsChanged', 'taskChanged'],
        Insecticide: ['farmLandsChanged', 'taskChanged'],
        Fertilize: ['farmLandsChanged', 'bagChanged', 'taskChanged'],
        Plant: ['farmLandsChanged', 'bagChanged', 'taskChanged'],
        Sell: ['bagChanged', 'taskChanged'],
        BuyGoods: ['bagChanged', 'taskChanged'],
        BatchClaimTaskReward: ['bagChanged', 'taskChanged'],
        ClaimTaskReward: ['bagChanged', 'taskChanged'],
        ClaimDailyReward: ['bagChanged', 'taskChanged'],
        HarvestRanch: ['ranchChanged', 'bagChanged', 'taskChanged'],
        PlaceAnimal: ['ranchChanged', 'bagChanged', 'taskChanged'],
        FeedAnimal: ['ranchChanged', 'bagChanged', 'taskChanged'],
        CleanAllRanch: ['ranchChanged', 'taskChanged'],
        TriggerProduce: ['ranchChanged', 'taskChanged'],
        AddFeed: ['ranchChanged', 'bagChanged', 'taskChanged'],
        CompleteBuildingUpgrade: ['ranchChanged', 'bagChanged', 'taskChanged'],
        CompleteRegionUnlock: ['ranchChanged', 'bagChanged', 'taskChanged'],
        UpgradeBuilding: ['ranchChanged', 'bagChanged', 'taskChanged'],
        Purchase: ['bagChanged'],
        ClaimShareReward: ['bagChanged'],
        RefreshShopBuy: ['bagChanged'],
        Buy: ['bagChanged'],
        ActivityOperate: ['bagChanged']
    };

    function markRoundChange(method) {
        var changes = state.roundChanges, flags = MUTATION_FLAGS[method];
        if (!changes || !flags) { return; }
        for (var i = 0; i < flags.length; i++) { changes[flags[i]] = true; }
    }

    var SCENE_OLD_FARM = 1;
    var SCENE_BIG_FARM = 2;
    var SCENE_RESTAURANT = 3;
    var SHOP_TYPE_SEED = 2;
    var SHOP_TYPE_CUB = 5;
    var SHOP_TYPE_RARE_SEED = 8;
    var CURRENCY_GOLD = 1001;
    var CURRENCY_COUPON = 1002;
    var CURRENCY_DIAMOND = 1004;
    var DAY_SHARE_ID = 1;
    var SHARE_CHANNEL_PRIVATE = 1;
    var SHARE_TASK_RE = /分享|转发|晒/;
    var SUPPORTED_ACTIVITY_BODY_TAGS = [102, 103, 105, 109, 110, 112, 116, 119, 120, 122, 123, 124, 125, 126, 130, 131, 134];
    var NO_AUTO_ACTIVITY_BODY_TAGS = [100, 101, 104, 106, 113, 114, 117, 118, 128, 129, 132, 133];
    var SUPPORTED_ACTIVITY_TYPES = [3, 4, 8, 11, 13, 15, 19, 21, 23, 24, 25, 26, 28, 29, 30, 34, 37];
    var NO_AUTO_ACTIVITY_TYPES = [2, 5, 6, 7, 9, 16, 17, 20, 32, 33, 35, 36];
    var ACTIVITY_BODY_NAMES = {
        100: 'empty',
        101: 'rand_shop',
        102: 'shop',
        103: 'daily_signin',
        104: 'draw',
        105: 'lottery',
        106: 'qqgroup',
        109: 'friend_recall',
        110: 'mega_event',
        112: 'progress_reward',
        113: 'send_gift',
        114: 'weather_mutant',
        116: 'charity_flower',
        117: 'random_drop',
        118: 'tech_tree',
        119: 'wish_sign',
        120: 'share_reward',
        122: 'growth_fund',
        123: 'newbie_open',
        124: 'task',
        125: 'invite_friend',
        126: 'global_count',
        128: 'add_buff',
        129: 'gift_send',
        130: 'maple_market',
        131: 'invite_gift',
        132: 'gift_shop',
        133: 'wish',
        134: 'report'
    };
    var TASK_TYPE_FARM_DAILY = 2;
    var TASK_TYPE_RANCH_GROWTH = 4;
    var TASK_TYPE_RANCH_DAILY = 5;
    var TASK_TYPE_RANCH_SIDE = 6;
    var RANCH_TASK_TYPES = [TASK_TYPE_RANCH_GROWTH, TASK_TYPE_RANCH_DAILY, TASK_TYPE_RANCH_SIDE];
    var ACTIVE_TYPE_DAILY = 1;
    var ACTIVE_TYPE_WEEKLY = 2;
    var CELL_STATUS_UNLOCKING = 7;
    var CELL_STATUS_PENDING_CONFIRM = 8;
    var FACILITY_STATE_VIRTUAL = 2;
    var FACILITY_STATE_READY = 3;
    var UPGRADE_STATE_UNKNOWN = 0;
    var UPGRADE_STATE_WAITING = 1;
    var UPGRADE_STATE_READY = 2;
    var MC_COND_LEVEL = 1;
    var MC_COND_RANCH_LEVEL = 2;
    var PHASE_MATURE = 6;
    var PHASE_DEAD = 7;
    var HARVEST_OP_SHELVES = 2;
    var HARVEST_OP_ANIMALS = 3;
    var BUCKET_ORGANIC = 1;

    // ---------------------------------------------------------------------
    // 8. 农场动作
    // ---------------------------------------------------------------------
    function addUniqueId(ids, id) {
        if (ids.indexOf(id) < 0) { ids.push(id); }
    }

    function classifyLands(lands) {
        var ids = { harvestIds: [], deadIds: [], waterIds: [], weedIds: [], insectIds: [], emptyIds: [] };
        for (var i = 0; i < lands.length; i++) {
            var L = lands[i];
            if (!L || !L.unlocked) { continue; }
            if (!L.plant || !L.plant.id) { addUniqueId(ids.emptyIds, L.id); continue; }
            var phase = L.plant.phase;
            if (phase === PHASE_MATURE) { addUniqueId(ids.harvestIds, L.id); }
            else if (phase === PHASE_DEAD) { addUniqueId(ids.deadIds, L.id); }
            else if (phase >= 1 && phase <= 5) {
                if (L.plant.dryNum > 0) { addUniqueId(ids.waterIds, L.id); }
                if (L.plant.weedOwners && L.plant.weedOwners.length) { addUniqueId(ids.weedIds, L.id); }
                if (L.plant.insectOwners && L.plant.insectOwners.length) { addUniqueId(ids.insectIds, L.id); }
            }
        }
        return ids;
    }

    function* farmCycle(summary) {
        var cfg = state.cfg;
        var refreshNeeded = false;
        var all = yield act('读取农田状态', SVC.plant, 'AllLands', ENC.allLands(0), DEC.allLands);
        if (!all.ok) { return; }
        var lands = (all.data && all.data.lands) || [];
        state.latestLands = lands;
        summary.lands = lands.length;
        if (!lands.length) { warn('未取到任何农田数据，跳过农场处理'); return; }

        var landsById = Object.create(null);
        lands.forEach(function (land) { landsById[land.id] = land; });
        var ids = classifyLands(lands);
        var harvestIds = ids.harvestIds, deadIds = ids.deadIds, emptyIds = ids.emptyIds;
        var waterIds = ids.waterIds, weedIds = ids.weedIds, insectIds = ids.insectIds;
        var harvestItems = [];
        if (cfg.farm.harvest && harvestIds.length) {
            var hr = yield act('收获成熟作物 x' + harvestIds.length, SVC.plant, 'Harvest', ENC.harvest(harvestIds, 0), DEC.harvest);
            if (hr.ok) {
                harvestItems = (hr.data && hr.data.items) || [];
                summary.harvested += harvestIds.length;
                var got = [];
                for (var k = 0; k < harvestItems.length; k++) { got.push(harvestItems[k].id + 'x' + harvestItems[k].count); }
                log('收获完成，获得物品数 ' + harvestItems.length + (got.length ? '（' + got.slice(0, 6).join(',') + '）' : ''));
                if ((cfg.farm.removeDead || cfg.farm.plant) && !state.tripped) {
                    var refreshed = yield act('读取收获后农田状态', SVC.plant, 'AllLands', ENC.allLands(0), DEC.allLands);
                    if (refreshed.ok && refreshed.data && refreshed.data.lands && refreshed.data.lands.length) {
                        refreshed.data.lands.forEach(function (land) { landsById[land.id] = land; });
                        state.latestLands = Object.keys(landsById).map(function (id) { return landsById[id]; });
                        var updated = classifyLands(refreshed.data.lands);
                        updated.deadIds.forEach(function (id) { addUniqueId(deadIds, id); });
                        updated.emptyIds.forEach(function (id) { addUniqueId(emptyIds, id); });
                    }
                }
            }
        }

        if (cfg.farm.removeDead && deadIds.length) {
            var rr = yield act('铲除枯萎作物 x' + deadIds.length, SVC.plant, 'RemovePlant', ENC.landIds(deadIds), DEC.landChange);
            if (rr.ok) {
                summary.removed += deadIds.length;
                refreshNeeded = true;
                deadIds.forEach(function (id) { addUniqueId(emptyIds, id); });
            }
        }

        if (cfg.farm.care) {
            if (waterIds.length) {
                var wr = yield act('浇水 x' + waterIds.length, SVC.plant, 'WaterLand', ENC.landIds(waterIds), DEC.landChange);
                if (wr.ok) { summary.watered += waterIds.length; }
            }
            if (weedIds.length) {
                var wdr = yield act('除草 x' + weedIds.length, SVC.plant, 'WeedOut', ENC.landIds(weedIds), DEC.landChange);
                if (wdr.ok) { summary.weeded += weedIds.length; }
            }
            if (insectIds.length) {
                var ir = yield act('捉虫 x' + insectIds.length, SVC.plant, 'Insecticide', ENC.landIds(insectIds), DEC.landChange);
                if (ir.ok) { summary.insect += insectIds.length; }
            }
        }

        if (state.tripped) { return; }
        if (cfg.farm.plant && emptyIds.length) {
            var plantedIds = yield farmPlant(emptyIds, landsById);
            summary.planted += plantedIds.length;
            if (plantedIds.length) { refreshNeeded = true; }
        }

        if (cfg.farm.sell && harvestItems.length) {
            var sellItems = yield* prepareHarvestSellItems(harvestItems);
            if (sellItems.length) {
                var sr = yield act('出售本次收获果实 x' + sellItems.length, SVC.item, 'Sell', ENC.sell(sellItems), DEC.sell);
                if (sr.ok) { summary.sold += sellItems.length; }
            }
        }
        if (refreshNeeded && !state.tripped) {
            var latest = yield act('读取铲除或补种后农田状态', SVC.plant, 'AllLands', ENC.allLands(0), DEC.allLands);
            if (latest.ok && latest.data && latest.data.lands.length) { state.latestLands = latest.data.lands; }
        }
    }

    function isSellableHarvestItem(itemId, itemTable, hasItemTable) {
        if (!(itemId > 0)) { return false; }
        if (!hasItemTable) { return true; }
        if (itemId === CURRENCY_GOLD || itemId === CURRENCY_COUPON || itemId === CURRENCY_DIAMOND) { return false; }
        var cfg = getTableRow(itemTable, itemId);
        if (!cfg) { return false; }
        var type = Number(cfg.type || 0);
        if (type === 5 || type === 7) { return false; } // Seed / Fertilizer
        if (type === 6) { return true; } // FruitType
        var hasPrice = Number(cfg.price || 0) > 0;
        var hasSells = (typeof cfg.sells === 'string' && cfg.sells.trim() !== '') ||
            (typeof cfg.cond_sells === 'string' && cfg.cond_sells.trim() !== '');
        return hasPrice || hasSells;
    }

    function* prepareHarvestSellItems(harvestItems) {
        var itemTable = getTable('ItemInfo');
        var hasItemTable = getAllTableRows(itemTable).length > 0;
        var byUid = Object.create(null);
        var byIdNeed = Object.create(null);
        var uidOrder = [];
        var idOrder = [];
        for (var i = 0; i < harvestItems.length; i++) {
            var h = harvestItems[i];
            if (!h || !(h.id > 0) || !(h.count > 0) || h.isLocked) { continue; }
            if (!isSellableHarvestItem(h.id, itemTable, hasItemTable)) { continue; }
            if (h.uid > 0) {
                var uk = h.uid + ':' + h.id;
                if (!byUid[uk]) {
                    byUid[uk] = { id: h.id, uid: h.uid, count: 0 };
                    uidOrder.push(uk);
                }
                byUid[uk].count += h.count;
            } else {
                if (!byIdNeed[h.id]) { idOrder.push(h.id); }
                byIdNeed[h.id] = (byIdNeed[h.id] || 0) + h.count;
            }
        }

        var result = [];
        var seenKey = Object.create(null);
        function pushUnique(entry) {
            if (!entry || !(entry.id > 0) || !(entry.count > 0)) { return; }
            var key = (entry.uid > 0 ? ('u:' + entry.uid + ':') : 'i:') + entry.id;
            if (seenKey[key]) {
                seenKey[key].count += entry.count;
                return;
            }
            var copy = { id: entry.id, count: entry.count };
            if (entry.uid > 0) { copy.uid = entry.uid; }
            seenKey[key] = copy;
            result.push(copy);
        }

        for (var u = 0; u < uidOrder.length; u++) { pushUnique(byUid[uidOrder[u]]); }

        if (idOrder.length) {
            var bagStacksById = Object.create(null);
            var bagReply = yield* optionalCall(SVC.item, 'Bag', new PB.Writer());
            var bagSub = bagReply && PB.sub(bagReply, 1);
            if (bagSub) {
                var bagItems = decodeItems(bagSub, 1);
                for (var bi = 0; bi < bagItems.length; bi++) {
                    var b = bagItems[bi];
                    if (!(b.id > 0) || !(b.count > 0)) { continue; }
                    (bagStacksById[b.id] || (bagStacksById[b.id] = [])).push(b);
                }
            }
            for (var k = 0; k < idOrder.length; k++) {
                var itemId = idOrder[k];
                var need = byIdNeed[itemId];
                var stacks = bagStacksById[itemId];
                if (stacks && stacks.length) {
                    for (var si = 0; si < stacks.length && need > 0; si++) {
                        var st = stacks[si];
                        if (st.isLocked || !(st.count > 0)) { continue; }
                        var take = Math.min(need, st.count);
                        pushUnique({ id: itemId, uid: st.uid > 0 ? st.uid : 0, count: take });
                        need -= take;
                    }
                } else if (!hasItemTable || !bagSub) {
                    pushUnique({ id: itemId, uid: 0, count: need });
                }
            }
        }
        return result;
    }

    function getConfigFactory() {
        var oops = state.modules[MOD_OOPS];
        var cf = oops && oops.oops && oops.oops.configFactory;
        if (cf && typeof cf.getConfig === 'function') { return cf; }
        var ids = state.moduleIds;
        for (var i = 0; i < ids.length; i++) {
            var ns = state.modules[ids[i]];
            cf = ns.oops && ns.oops.configFactory;
            if (cf && typeof cf.getConfig === 'function') { return cf; }
            cf = ns.configFactory;
            if (cf && typeof cf.getConfig === 'function') { return cf; }
        }
        return null;
    }

    function getTable(name) {
        var cf = getConfigFactory();
        return cf && typeof cf.getConfig === 'function' ? cf.getConfig(name) : null;
    }

    function getAllTableRows(table) {
        if (!table) { return []; }
        var rows = (typeof table.getAllConfigs === 'function' && table.getAllConfigs()) || table._configs || table.configs;
        if (!rows) { return []; }
        if (Array.isArray(rows)) { return rows; }
        if (typeof rows.values === 'function') { return Array.from(rows.values()); }
        return Object.keys(rows).map(function (key) { return rows[key]; });
    }

    function getTableRow(table, id) {
        if (!table) { return null; }
        if (typeof table.getConfig === 'function') { return table.getConfig(id); }
        var rows = table._configs || table.configs;
        if (rows && typeof rows.get === 'function') { return rows.get(id) || rows.get(String(id)); }
        if (rows && !Array.isArray(rows) && rows[id]) { return rows[id]; }
        return getAllTableRows(table).find(function (row) { return row && Number(row.id) === id; });
    }

    function getSeedInfo(itemId, catalogMap) {
        var itemCfg = getTableRow(getTable('ItemInfo'), itemId);
        var plantTable = getTable('Plant');
        var plantCfg;
        if (plantTable) {
            var cache = state.plantIndex;
            if (!cache || cache.table !== plantTable || !cache.hasRows) {
                var bySeed = Object.create(null);
                var rows = getAllTableRows(plantTable);
                rows.forEach(function (p) {
                    var id = p && Number(p.seed_id || p.seedId);
                    if (id > 0) { bySeed[id] = p; }
                });
                cache = state.plantIndex = { table: plantTable, bySeed: bySeed, hasRows: rows.length > 0 };
            }
            plantCfg = cache.bySeed[itemId] || getTableRow(plantTable, itemId);
            // Plant is normally indexed by plant ID, not by seed ID.
            if (plantCfg && (plantCfg.seed_id || plantCfg.seedId) &&
                Number(plantCfg.seed_id || plantCfg.seedId) !== itemId) { plantCfg = null; }
        }
        var phases = plantCfg && plantCfg.grow_phases;
        var growSeconds = typeof phases === 'string' ? phases.split(';').reduce(function (total, part) {
            return total + (Number(part.split(':')[1]) || 0);
        }, 0) : 0;
        return {
            itemId: itemId, name: itemCfg && itemCfg.name, level: itemCfg && Number(itemCfg.level),
            valid: !!((itemCfg && Number(itemCfg.type) === 5) || plantCfg || catalogMap[itemId]),
            growSeconds: growSeconds, isMultiLand: !!(plantCfg && Number(plantCfg.size) > 1),
            landLevelNeed: Number((plantCfg && plantCfg.land_level_need) || 0)
        };
    }

    function* loadBagMap(sceneId) {
        var bagMap = Object.create(null);
        function merge(items) {
            items.forEach(function (item) {
                if (item.id > 0 && item.count > 0) {
                    bagMap[item.id] = Math.max(bagMap[item.id] || 0, item.count);
                }
            });
        }
        var bag = yield rpc(SVC.item, 'Bag', ENC.empty(), DEC.bag, '读取背包');
        if (bag.ok && bag.data) { merge(bag.data.items); }
        var sceneBag = yield rpc(SVC.item, 'GetBag', ENC.getBag(sceneId), DEC.getBag, '读取场景背包');
        if (sceneBag.ok && sceneBag.data) { merge(sceneBag.data.items); }
        else if (!sceneBag.ok) { warn('读取场景背包失败，继续使用普通背包：' + sceneBag.error); }
        return bagMap;
    }

    function* loadShopCatalog(sceneId, shopType) {
        var profiles = yield rpc(SVC.shop, 'ShopProfiles', ENC.shopProfiles(sceneId), DEC.shopProfiles, '读取商店列表');
        if (!profiles.ok || !profiles.data) { return []; }
        var list = profiles.data.profiles;
        var shop = list.find(function (p) { return p.shopType === shopType && p.shopId > 0; });
        if (!shop && shopType === SHOP_TYPE_SEED) {
            shop = list.find(function (p) { return p.shopId > 0 && /种子|seed/i.test(p.name); });
        }
        if (!shop) { return []; }
        var info = yield rpc(SVC.shop, 'ShopInfo', ENC.shopInfo(shop.shopId), DEC.shopInfo, '读取商店商品');
        if (!info.ok || !info.data) { return []; }
        var now = ts();
        return info.data.goods.map(function (it) {
            var price = it.price;
            if (it.discountPrice > 0 && it.discountStart > 0 && it.discountEnd > 0 && now >= it.discountStart && now <= it.discountEnd) {
                price = it.discountPrice;
            }
            return {
                goodsId: it.goodsId, itemId: it.itemId, price: price, limitCount: it.limitCount,
                boughtNum: it.boughtNum, unlocked: it.unlocked
            };
        });
    }

    function remainLimit(goods) {
        return goods.limitCount > 0 ? Math.max(0, goods.limitCount - goods.boughtNum) : Infinity;
    }

    function canBuy(goods) {
        return goods.goodsId > 0 && goods.itemId > 0 && goods.unlocked !== false && remainLimit(goods) > 0;
    }

    function byHighestPrice(a, b) { return b.price - a.price || a.goodsId - b.goodsId; }

    function pickBest24hSeed(catalog) {
        var candidates = catalog.filter(function (c) { return canBuy(c) && !c.seed.isMultiLand; });
        var exact = candidates.filter(function (c) { return c.seed.growSeconds >= 82800 && c.seed.growSeconds <= 90000; });
        if (exact.length) { return exact.sort(byHighestPrice)[0]; }
        var known = candidates.filter(function (c) { return c.seed.growSeconds > 0; });
        if (known.length) {
            log('种子商店无可购买的24h种子，选择生长时间最接近24h的种子');
            return known.sort(function (a, b) {
                return Math.abs(a.seed.growSeconds - 86400) - Math.abs(b.seed.growSeconds - 86400) || byHighestPrice(a, b);
            })[0];
        }
        if (candidates.length) { warn('种子生长时间未知（Plant表无可用数据），改买最贵的已解锁种子'); }
        return candidates.sort(byHighestPrice)[0];
    }

    function compatibleLands(ids, seed, landsById) {
        return ids.filter(function (id) {
            var land = landsById && landsById[id];
            return !land || land.level == null || land.level >= seed.landLevelNeed;
        });
    }

    function* plantSeed(seed, landIds) {
        if (!landIds.length || state.tripped) { return []; }
        var cfg = state.cfg;
        var label = '补种（种子 ' + seed.itemId + '）';
        var groups = landIds.map(function (id) { return { seedId: seed.itemId, landIds: [id] }; });
        var probeSingle = !state.plantSingleMode && landIds.length > 1;
        var r;
        if (probeSingle) {
            yield sleep(randInt(cfg.delayMin, cfg.delayMax));
            if (state.tripped) { return []; }
            r = yield rpc(SVC.plant, 'Plant', ENC.plant(groups), DEC.landChange, label);
            if (r.ok) {
                noteOk();
                markRoundChange('Plant');
                log('补种完成：' + landIds.length + ' 块地，种子物品 ID ' + seed.itemId);
                return landIds;
            }
            if (r.notReady || !r.code) { noteError(label, r); return []; }
        }

        var plantedIds = [];
        for (var i = 0; i < groups.length && !state.tripped; i++) {
            // 批量业务错误后立即探测首块地，其余单地请求短间隔发送。
            if (!probeSingle || i > 0) {
                yield sleep(randInt(Math.min(cfg.delayMin, 220), Math.min(cfg.delayMax, 420)));
                if (state.tripped) { break; }
            }
            r = yield rpc(SVC.plant, 'Plant', ENC.plant([groups[i]]), DEC.landChange, label);
            if (r.ok) {
                noteOk();
                markRoundChange('Plant');
                plantedIds.push(landIds[i]);
                if (probeSingle && i === 0) {
                    state.plantSingleMode = true;
                    log('批量补种被拒绝，已切换为单地补种');
                }
            } else if (r.notReady || !r.code) {
                noteError(label + ' 地块 ' + landIds[i], r);
                break;
            } else if (i === 0) {
                warn('跳过不可种植种子 ' + seed.itemId + '：' + r.error);
                return [];
            } else {
                warn('跳过无法补种的地块 ' + landIds[i] + '（种子 ' + seed.itemId + '）：' + r.error);
            }
        }
        if (plantedIds.length) { log('补种完成：' + plantedIds.length + ' 块地，种子物品 ID ' + seed.itemId); }
        return plantedIds;
    }

    function* farmPlant(emptyLandIds, landsById) {
        var cfg = state.cfg;
        var bagMap = yield loadBagMap(SCENE_OLD_FARM);
        var catalog = yield loadShopCatalog(SCENE_OLD_FARM, SHOP_TYPE_SEED);
        var catalogMap = Object.create(null);
        catalog.forEach(function (c) { catalogMap[c.itemId] = c; });
        catalog.forEach(function (c) { c.seed = getSeedInfo(c.itemId, catalogMap); });
        var remaining = emptyLandIds.slice();
        // Use lower-level plots first for seeds that can grow on either level.
        remaining.sort(function (a, b) {
            return Number((landsById[a] || {}).level || 0) - Number((landsById[b] || {}).level || 0);
        });
        var fixed = cfg.plantStrategy === 'fixed' && cfg.seedId > 0;
        var owned = Object.keys(bagMap).map(function (id) { return getSeedInfo(Number(id), catalogMap); })
            .filter(function (seed) {
                return (fixed ? seed.itemId === cfg.seedId : seed.valid) && !seed.isMultiLand &&
                    compatibleLands(remaining, seed, landsById).length;
            });
        if (!owned.length && !catalog.length) {
            warn('没有可用种子：背包物品数 ' + Object.keys(bagMap).length +
                ' / ItemInfo表 ' + getAllTableRows(getTable('ItemInfo')).length +
                ' / Plant表 ' + getAllTableRows(getTable('Plant')).length + ' / 商店商品数 0');
        }
        var plantedIds = [];
        if (cfg.plantStrategy !== 'buy') {
            owned.sort(function (a, b) {
                return ((catalogMap[b.itemId] || {}).price || 0) - ((catalogMap[a.itemId] || {}).price || 0) ||
                    b.growSeconds - a.growSeconds || bagMap[b.itemId] - bagMap[a.itemId] || a.itemId - b.itemId;
            });
            for (var i = 0; i < owned.length && remaining.length && !state.tripped; i++) {
                var seed = owned[i];
                var batch = compatibleLands(remaining, seed, landsById).slice(0, bagMap[seed.itemId]);
                var done = yield plantSeed(seed, batch);
                if (done.length) {
                    plantedIds = plantedIds.concat(done);
                    remaining = remaining.filter(function (id) { return done.indexOf(id) < 0; });
                }
            }
        }
        if (!remaining.length || state.tripped || (fixed && bagMap[cfg.seedId] > 0)) { return plantedIds; }
        var compatible = catalog.filter(function (c) { return compatibleLands(remaining, c.seed, landsById).length; });
        var chosen = fixed ? compatible.find(function (c) {
            return c.itemId === cfg.seedId && canBuy(c) && !c.seed.isMultiLand;
        }) : pickBest24hSeed(compatible);
        if (!chosen) {
            if (fixed) { warn('指定种子不可购买或不适合当前空地：' + cfg.seedId); }
            return plantedIds;
        }
        var target = compatibleLands(remaining, chosen.seed, landsById);
        var want = Math.min(target.length, remainLimit(chosen));
        var grow = chosen.seed.growSeconds;
        var label = fixed ? '购买指定种子' : (grow >= 82800 && grow <= 90000 ? '购买最贵24h种子' : '购买替代种子');
        var buy = yield act(label + ' goods=' + chosen.goodsId + ' item=' + chosen.itemId +
            ' 价格=' + chosen.price + (grow > 0 ? ' (' + (grow / 3600).toFixed(1) + 'h)' : ' (时长未知)') + ' x' + want,
            SVC.shop, 'BuyGoods', ENC.buyGoods(chosen.goodsId, want, chosen.price), DEC.buyGoods);
        if (buy.ok && !state.tripped) {
            plantedIds = plantedIds.concat(yield plantSeed(chosen.seed, target.slice(0, want)));
        }
        return plantedIds;
    }

    // ---------------------------------------------------------------------
    // 9. 任务（农场 / 牧场共用 TaskService）
    // ---------------------------------------------------------------------
    function* claimTasks(sceneId, taskTypes, label, summary, sharedSet) {
        var allowed = Array.isArray(taskTypes) ? taskTypes : [taskTypes];
        var ti = yield act('读取' + label + '任务', SVC.task, 'TaskInfo', ENC.taskInfo(sceneId), DEC.taskInfo);
        if (!ti.ok) { return 0; }
        var tasks = (ti.data && ti.data.tasks) || [];
        var ids = [];
        var needShare = false;
        for (var i = 0; i < tasks.length; i++) {
            var t = tasks[i];
            if (allowed.indexOf(t.taskType) < 0) { continue; }
            if (t.claimed) { continue; }
            if (!t.unlocked) { continue; }
            if (t.totalProgress > 0 && t.progress < t.totalProgress) {
                if (SHARE_TASK_RE.test(t.desc || '')) { needShare = true; }
                continue;
            }
            if (t.id > 0) { addUniqueId(ids, t.id); }
        }
        if (needShare && !state.tripped) {
            yield* reportSelfShare(DAY_SHARE_ID, sharedSet || Object.create(null));
        }
        var claimed = 0;
        if (ids.length) {
            var batch = yield act('领取' + label + '任务奖励 x' + ids.length, SVC.task, 'BatchClaimTaskReward', ENC.batchClaim(ids), DEC.taskClaim);
            if (batch.ok) {
                claimed = ids.length;
            } else {
                for (var k = 0; k < ids.length && !state.tripped; k++) {
                    var one = yield act('领取' + label + '任务 id=' + ids[k], SVC.task, 'ClaimTaskReward', ENC.claimTask(ids[k]), DEC.taskClaim);
                    if (one.ok) { claimed++; }
                }
            }
        }
        return claimed;
    }

    function* claimActiveChests(sceneId, label, summary, optional) {
        var ti;
        if (optional) {
            ti = yield rpc(SVC.task, 'TaskInfo', ENC.taskInfo(sceneId), DEC.taskInfo, '读取' + label + '活跃度');
            if (!ti || !ti.ok || !ti.data) {
                if (ti && !ti.ok) { warn('读取' + label + '活跃度跳过：' + (ti.error || '')); }
                return;
            }
        } else {
            ti = yield act('读取' + label + '活跃度', SVC.task, 'TaskInfo', ENC.taskInfo(sceneId), DEC.taskInfo);
            if (!ti.ok || !ti.data) { return; }
        }
        var actives = ti.data.actives || [];
        var byType = Object.create(null);
        for (var i = 0; i < actives.length; i++) {
            var a = actives[i];
            if (a.type !== ACTIVE_TYPE_DAILY && a.type !== ACTIVE_TYPE_WEEKLY) { continue; }
            for (var j = 0; j < a.rewards.length; j++) {
                var rw = a.rewards[j];
                if (rw.status === 1 && a.progress >= rw.needProgress && rw.pointId > 0) {
                    if (!byType[a.type]) { byType[a.type] = []; }
                    addUniqueId(byType[a.type], rw.pointId);
                }
            }
        }
        var types = [ACTIVE_TYPE_DAILY, ACTIVE_TYPE_WEEKLY];
        for (var tiIdx = 0; tiIdx < types.length && !state.tripped; tiIdx++) {
            var activeType = types[tiIdx];
            var points = byType[activeType];
            if (!points || !points.length) { continue; }
            var typeLabel = activeType === ACTIVE_TYPE_WEEKLY ? '周活跃' : '日活跃';
            if (optional) {
                yield sleep(randInt(state.cfg.delayMin, state.cfg.delayMax));
                if (state.tripped) { return; }
                var optRes = yield rpc(SVC.task, 'ClaimDailyReward', ENC.claimDaily(activeType, points), DEC.taskClaim,
                    '领取' + label + typeLabel + '宝箱 x' + points.length);
                if (optRes && optRes.ok) {
                    markRoundChange('ClaimDailyReward');
                    summary.activeChests += points.length;
                    log('领取' + label + typeLabel + '宝箱 x' + points.length);
                } else {
                    warn('领取' + label + typeLabel + '宝箱跳过：' + ((optRes && optRes.error) || ''));
                }
            } else {
                var res = yield act('领取' + label + typeLabel + '宝箱 x' + points.length,
                    SVC.task, 'ClaimDailyReward', ENC.claimDaily(activeType, points), DEC.taskClaim);
                if (res.ok) { summary.activeChests += points.length; }
            }
        }
    }

    // ---------------------------------------------------------------------
    // 10. 牧场动作
    // ---------------------------------------------------------------------
    function getSelfModel() {
        for (var i = 0; i < state.moduleIds.length; i++) {
            var ns = state.modules[state.moduleIds[i]];
            if (!ns) { continue; }
            var model = ns.selfModel || (ns.GlobalData && ns.GlobalData.selfModel) || (ns.default && ns.default.selfModel);
            if (model) { return model; }
        }
        return null;
    }

    function parseCostItems(raw) {
        if (!raw) { return []; }
        if (Array.isArray(raw)) {
            return raw.map(function (item) {
                if (!item || typeof item !== 'object') { return null; }
                var id = Number(item.id || item.item_id || 0);
                var count = Number(item.count !== undefined ? item.count : item.price) || 0;
                return id > 0 && count > 0 ? { id: id, count: count } : null;
            }).filter(Boolean);
        }
        if (typeof raw !== 'string') { return []; }
        return raw.split(';').map(function (part) { return part.trim(); }).filter(Boolean).map(function (part) {
            var segs = part.split(':');
            var id = Number(segs[0]) || 0;
            var count = Number(segs[1]) || 0;
            return id > 0 && count > 0 ? { id: id, count: count } : null;
        }).filter(Boolean);
    }

    function isUpgradeConditionsMet(rawConds, selfModel) {
        if (!rawConds || !selfModel) { return true; }
        var selfLevel = Number(selfModel.level) || 0;
        var ranchLevel = Number(selfModel.bigFarmLevel) || 0;
        var entries = [];
        if (Array.isArray(rawConds)) {
            for (var i = 0; i < rawConds.length; i++) {
                var c = rawConds[i];
                if (typeof c === 'string') {
                    var ps = c.split(':');
                    entries.push({ type: Number(ps[0]) || 0, val: Number(ps[1]) || 0 });
                } else if (c && typeof c === 'object') {
                    entries.push({
                        type: Number(c.type || c.cond_type) || 0,
                        val: Number(c.value !== undefined ? c.value : (c.val !== undefined ? c.val : c.level)) || 0
                    });
                }
            }
        } else if (typeof rawConds === 'string') {
            var parts = rawConds.split(';');
            for (var j = 0; j < parts.length; j++) {
                var trimmed = parts[j].trim();
                if (!trimmed) { continue; }
                var kv = trimmed.split(':');
                entries.push({ type: Number(kv[0]) || 0, val: Number(kv[1]) || 0 });
            }
        }
        for (var k = 0; k < entries.length; k++) {
            var e = entries[k];
            if (!(e.val > 0)) { continue; }
            if (e.type === MC_COND_LEVEL && selfLevel > 0 && selfLevel < e.val) { return false; }
            if (e.type === MC_COND_RANCH_LEVEL && ranchLevel > 0 && ranchLevel < e.val) { return false; }
        }
        return true;
    }

    function* ranchUpgradeCycle(parsedCells, summary) {
        var cfg = state.cfg;
        if (!parsedCells) { return null; }
        var nowMs = ts();
        var readyInstIds = [];
        var allItems = (parsedCells.facilities || []).concat(parsedCells.buildingItems || []);
        for (var i = 0; i < allItems.length; i++) {
            var item = allItems[i];
            if (!(item && item.instanceId > 0)) { continue; }
            var ready = item.upgradeState === UPGRADE_STATE_READY ||
                (item.upgradeState === UPGRADE_STATE_WAITING && item.upgradeEndTime > 0 && toEpochMs(item.upgradeEndTime) <= nowMs);
            if (ready) { addUniqueId(readyInstIds, item.instanceId); }
        }

        var completedAny = false;
        for (var ri = 0; ri < readyInstIds.length && !state.tripped && state.cfg.ranch.upgrade; ri++) {
            var instId = readyInstIds[ri];
            yield sleep(randInt(cfg.delayMin, cfg.delayMax));
            if (state.tripped || !state.cfg.ranch.upgrade) { return parsedCells; }
            var done = yield* optionalCall(SVC.homestead, 'CompleteBuildingUpgrade', new PB.Writer().int(1, instId));
            if (done) {
                completedAny = true;
                markRoundChange('CompleteBuildingUpgrade');
                summary.ranchUpgraded++;
                log('牧场设施升级完成：instId=' + instId);
            }
        }

        var readyRegions = parsedCells.readyRegions || [];
        for (var rgi = 0; rgi < readyRegions.length && !state.tripped && state.cfg.ranch.upgrade; rgi++) {
            var regionId = readyRegions[rgi];
            yield sleep(randInt(cfg.delayMin, cfg.delayMax));
            if (state.tripped || !state.cfg.ranch.upgrade) { return parsedCells; }
            var regDone = yield* optionalCall(SVC.homestead, 'CompleteRegionUnlock', new PB.Writer().int(1, regionId));
            if (regDone) {
                completedAny = true;
                markRoundChange('CompleteRegionUnlock');
                summary.ranchUpgraded++;
                log('牧场区域解锁完成：regionId=' + regionId);
            }
        }

        if (completedAny && !state.tripped) {
            var refreshed = yield* optionalCall(SVC.homestead, 'AllCells', new PB.Writer());
            if (refreshed) { parsedCells = parseAllCells(refreshed); }
        }

        if (state.tripped || !state.cfg.ranch.upgrade) { return parsedCells; }

        yield* ensurePastureConfigs('MCFacilityConfig');
        var facilityRows = getAllTableRows(getTable('MCFacilityConfig'));
        var byFid = Object.create(null);
        for (var fi = 0; fi < facilityRows.length; fi++) {
            var row = facilityRows[fi];
            var fid = Number(row && (row.facility_id || row.id)) || 0;
            if (fid > 0) { byFid[fid] = row; }
        }
        if (!Object.keys(byFid).length) { return parsedCells; }

        var selfModel = getSelfModel();
        var candidates = [];
        var seenCand = Object.create(null);
        var currentItems = (parsedCells.facilities || []).concat(parsedCells.buildingItems || []);
        for (var ci = 0; ci < currentItems.length; ci++) {
            var f = currentItems[ci];
            if (!(f && f.instanceId > 0 && f.facilityId > 0) || seenCand[f.instanceId]) { continue; }
            seenCand[f.instanceId] = true;
            if (f.upgradeState !== UPGRADE_STATE_UNKNOWN) { continue; }
            if (f.state === FACILITY_STATE_VIRTUAL || f.state === FACILITY_STATE_READY) { continue; }
            candidates.push(f);
        }

        var attempts = 0;
        for (var k = 0; k < candidates.length && attempts < 5 && !state.tripped && state.cfg.ranch.upgrade; k++) {
            var cand = candidates[k];
            var curRow = byFid[cand.facilityId];
            var nextId = Number(curRow && curRow.next_facility_id) || 0;
            var nextRow = nextId > 0 ? byFid[nextId] : null;
            if (!nextId || !nextRow) { continue; }
            if (!isUpgradeConditionsMet(nextRow.upgrade_conditions, selfModel)) { continue; }
            var costs = parseCostItems(nextRow.upgrade_cost);
            var hasRestrictedCurrency = costs.some(function (c) {
                return c.id === CURRENCY_DIAMOND || c.id === CURRENCY_COUPON;
            });
            if (hasRestrictedCurrency) { continue; }
            yield sleep(randInt(cfg.delayMin, cfg.delayMax));
            if (state.tripped || !state.cfg.ranch.upgrade) { break; }
            attempts++;
            var up = yield* optionalCall(SVC.homestead, 'UpgradeBuilding', new PB.Writer().int(1, cand.instanceId));
            if (up) {
                markRoundChange('UpgradeBuilding');
                summary.ranchUpgraded++;
                var curLv = cand.level || Number(curRow && curRow.level) || 0;
                var nextLv = Number(nextRow && nextRow.level) || (curLv + 1);
                var fName = (curRow && curRow.name) || (nextRow && nextRow.name) || ('设施' + cand.facilityId);
                log('牧场设施升级：' + fName + ' Lv.' + curLv + ' -> Lv.' + nextLv + ' (instId=' + cand.instanceId + ')');
            }
        }
        return parsedCells;
    }

    function* ranchCycle(summary) {
        var hostGid = resolveHostGid();
        var cfg = state.cfg;
        var cellFeedMachines = null;
        var parsedCells = null;
        var cells = yield* optionalCall(SVC.homestead, 'AllCells', new PB.Writer());
        if (cells) {
            parsedCells = parseAllCells(cells);
            if (cfg.ranch.upgrade && !state.tripped) {
                parsedCells = (yield* ranchUpgradeCycle(parsedCells, summary)) || parsedCells;
            }
            if (parsedCells.ranchIds.length) {
                mergeRanchIds(parsedCells.ranchIds);
            }
            if (parsedCells.feedMachines.length) {
                cellFeedMachines = parsedCells.feedMachines;
            }
        }
        var manageAnimals = cfg.ranch.harvest || cfg.ranch.place !== false || cfg.ranch.feed || cfg.ranch.cleanStroke;
        if (!manageAnimals || state.tripped) { return; }
        var detail = yield act('读取牧场详情', SVC.animal, 'GetRanchDetail',
            ENC.ranchDetail(0, state.ranchInstIds), DEC.ranchDetail);
        if (!detail.ok) {
            if (!state.tripped) {
                warn('读取牧场失败（可能尚未解锁牧场，需 25 级，ranchInstIds=' +
                    state.ranchInstIds.join(',') + '）：' + (detail.error || ''));
            }
            return;
        }
        var ranches = (detail.data && detail.data.ranches) || [];
        state.latestRanches = ranches;
        if (!ranches.length) {
            warn('未取到牧场数据：可能尚未解锁牧场（需 25 级）或未进入牧场场景，已跳过牧场处理');
            return;
        }
        for (var i = 0; i < ranches.length; i++) { mergeRanchIds([ranches[i].ranchInstId]); }
        var totalAnimals = 0, totalShelves = 0;
        for (var r = 0; r < ranches.length; r++) {
            totalAnimals += (ranches[r].animals || []).length;
            totalShelves += (ranches[r].shelves || []).length;
        }
        summary.ranchRanches = ranches.length;
        summary.ranchAnimals = totalAnimals;
        log('牧场：棚舍 ' + ranches.length + ' 个，动物 ' + totalAnimals + ' 只，货架 ' + totalShelves + ' 个');

        var harvestedAnimals = false;
        if (cfg.ranch.harvest) {
            var animalRanchIds = [], shelfRanchIds = [], deliverTargets = [];
            var animalCount = 0, shelfCount = 0;
            for (var r2 = 0; r2 < ranches.length; r2++) {
                var rr = ranches[r2];
                var animals = rr.animals || [];
                for (var a = 0; a < animals.length; a++) {
                    if (animals[a].canHarvest === true) {
                        addUniqueId(animalRanchIds, rr.ranchInstId);
                        animalCount++;
                    }
                    if (animals[a].canDeliver === true && rr.ranchInstId > 0 && animals[a].animalInstId > 0) {
                        deliverTargets.push({ ranch_inst_id: rr.ranchInstId, animal_inst_id: animals[a].animalInstId });
                    }
                }
                var shelves = rr.shelves || [];
                for (var s = 0; s < shelves.length; s++) {
                    if (shelves[s].canCollect === true) {
                        addUniqueId(shelfRanchIds, rr.ranchInstId);
                        shelfCount++;
                    }
                }
            }
            if (animalRanchIds.length) {
                var ah = yield act('收获动物 x' + animalCount, SVC.animal, 'HarvestRanch',
                    ENC.harvestRanch(HARVEST_OP_ANIMALS, animalRanchIds, null, null), DEC.ranchChange);
                if (ah.ok) {
                    summary.ranchHarvested += animalCount;
                    harvestedAnimals = true;
                }
            }
            if (shelfRanchIds.length) {
                var sh = yield act('收取货架产物 x' + shelfCount, SVC.animal, 'HarvestRanch',
                    ENC.harvestRanch(HARVEST_OP_SHELVES, shelfRanchIds, null, null), DEC.ranchChange);
                if (sh.ok) { summary.ranchHarvested += shelfCount; }
            }
            if (!state.tripped && deliverTargets.length) {
                var tp = yield act('赶动物生产 x' + deliverTargets.length, SVC.animal, 'TriggerProduce',
                    ENC.triggerProduce(hostGid || 0, deliverTargets), DEC.ranchChange);
                if (tp.ok) {
                    summary.ranchProduced += deliverTargets.length;
                    if (tp.data && tp.data.ranches && tp.data.ranches.length) {
                        state.latestRanches = ranches = tp.data.ranches;
                    }
                }
            }
            if (!animalRanchIds.length && !shelfRanchIds.length && !deliverTargets.length) {
                log('牧场暂无可收获的动物或货架产物');
            }
        }

        if (state.tripped) { return; }
        var freshForPlacement = true;
        if (summary.ranchHarvested > 0) {
            var refreshed = yield act('读取收获后牧场详情', SVC.animal, 'GetRanchDetail',
                ENC.ranchDetail(0, state.ranchInstIds), DEC.ranchDetail);
            var hasFreshRanches = !!(refreshed.ok && refreshed.data && refreshed.data.ranches.length);
            freshForPlacement = !harvestedAnimals || hasFreshRanches;
            if (hasFreshRanches) { state.latestRanches = ranches = refreshed.data.ranches; }
        }
        if (state.tripped) { return; }
        if (freshForPlacement && cfg.ranch.place !== false) {
            yield ranchPlaceAnimals(ranches, summary, hostGid);
        }
        if (state.tripped) { return; }
        if (cfg.ranch.cleanStroke) {
            var hazardRanchIds = [];
            for (var r3 = 0; r3 < ranches.length; r3++) {
                if ((ranches[r3].hazards || []).length > 0) { hazardRanchIds.push(ranches[r3].ranchInstId); }
            }
            if (hazardRanchIds.length) {
                var cl = yield act('清扫牧场 x' + hazardRanchIds.length, SVC.ranch, 'CleanAllRanch',
                    ENC.cleanAllRanch(hostGid || 0, hazardRanchIds), DEC.ranchChange);
                if (cl.ok) { summary.ranchCleaned += hazardRanchIds.length; }
            }
        }

        if (!state.tripped && cfg.ranch.feed) {
            yield ranchFeed(ranches, summary, hostGid, cellFeedMachines);
        }
        if (summary.ranchPlaced > 0 && !state.tripped) {
            var latest = yield act('读取补养后牧场详情', SVC.animal, 'GetRanchDetail',
                ENC.ranchDetail(0, state.ranchInstIds), DEC.ranchDetail);
            if (latest.ok && latest.data && latest.data.ranches.length) { state.latestRanches = latest.data.ranches; }
        }
    }

    var PASTURE_CONFIG_NAMES = ['MCAnimalConfig', 'MCAnimalMutation', 'MCAnimalShine', 'MCFacilityConfig'];

    function hasPastureConfigs(requireTable) {
        if (requireTable && requireTable !== 'MCAnimalConfig') {
            return getAllTableRows(getTable(requireTable)).length > 0;
        }
        var helper = state.animalConfigHelper;
        if (helper && typeof helper.getAllAnimals === 'function') {
            var rows = helper.getAllAnimals();
            if (rows && rows.length) { return true; }
        }
        return getAllTableRows(getTable('MCAnimalConfig')).length > 0;
    }

    function* ensurePastureConfigs(requireTable) {
        if (hasPastureConfigs(requireTable)) { return true; }
        var oops = state.oops || (state.modules[MOD_OOPS] && state.modules[MOD_OOPS].oops);
        var cf = (oops && oops.configFactory) || getConfigFactory();
        if (!oops || !oops.res || typeof oops.res.loadBundle !== 'function' || !cf) { return false; }
        try {
            yield awaitPromise(oops.res.loadBundle('mcRes'), 8000);
            var pw = state.pastureWorld;
            if (pw && typeof pw.registerConfigs === 'function') {
                try { pw.registerConfigs(); } catch (e) { }
            }
            if (typeof cf.preloadRawConfigs === 'function') {
                yield awaitPromise(cf.preloadRawConfigs({ names: PASTURE_CONFIG_NAMES }), 8000);
            }
            if (typeof cf.parseConfigSync === 'function') {
                for (var i = 0; i < PASTURE_CONFIG_NAMES.length; i++) {
                    try { cf.parseConfigSync(PASTURE_CONFIG_NAMES[i]); } catch (e) { }
                }
            }
            if (!hasPastureConfigs(requireTable) && typeof cf.initialize === 'function') {
                yield awaitPromise(cf.initialize({ names: PASTURE_CONFIG_NAMES }), 8000);
            }
        } catch (e) {
            warn('懒加载牧场配置表失败（已跳过）：' + (e && e.message ? e.message : e));
        }
        var loaded = hasPastureConfigs(requireTable);
        if (loaded) {
            log('已懒加载牧场配置表（mcRes）');
        }
        return loaded;
    }

    function makeCubResolver() {
        var helper = state.animalConfigHelper;
        var animalTable = getTable('MCAnimalConfig');
        var animalsById = Object.create(null), cubsById = Object.create(null);
        var rows = helper && typeof helper.getAllAnimals === 'function' ? helper.getAllAnimals() : null;
        if (!rows || !rows.length) { rows = getAllTableRows(animalTable); }
        rows.forEach(function (animal) {
            if (!animal || !(Number(animal.id) > 0)) { return; }
            var animalId = Number(animal.id);
            animalsById[animalId] = animal;
            if (Number(animal.cub_item_id) > 0) {
                cubsById[animal.cub_item_id] = { animal: animal, animalId: animalId, cubItemId: 0 };
            }
            if (Number(animal.shine_item_id) > 0) {
                cubsById[animal.shine_item_id] = {
                    animal: animal, animalId: animalId, cubItemId: Number(animal.shine_item_id)
                };
            }
        });
        function getAnimal(id) { return animalsById[id] || getTableRow(animalTable, id); }
        getAllTableRows(getTable('MCAnimalMutation')).forEach(function (mutation) {
            if (!mutation || Number(mutation.mutation_type) !== 1 || !(Number(mutation.giant_cub_item_id) > 0)) { return; }
            var animalId = Number(mutation.animal_id), animal = getAnimal(animalId);
            if (animal && animalId > 0) {
                var giantId = Number(mutation.giant_cub_item_id);
                cubsById[giantId] = { animal: animal, animalId: animalId, cubItemId: giantId };
            }
        });
        getAllTableRows(getTable('MCAnimalShine')).forEach(function (shine) {
            if (!shine || !(Number(shine.cub_item_id) > 0)) { return; }
            var animalId = Number(shine.animal_id), animal = getAnimal(animalId);
            if (animal && animalId > 0) {
                var shineId = Number(shine.cub_item_id);
                cubsById[shineId] = { animal: animal, animalId: animalId, cubItemId: shineId };
            }
        });
        return {
            getAnimal: getAnimal,
            resolveCub: function (id) {
                if (helper && typeof helper.resolveCubItem === 'function') {
                    var cub = helper.resolveCubItem(id);
                    if (cub && cub.animal && Number(cub.animalId) > 0) {
                        var resolvedCubItemId = 0;
                        if (cub.cubItemId !== undefined) {
                            resolvedCubItemId = Number(cub.cubItemId) > 0 ? Number(cub.cubItemId) : 0;
                        } else if (cub.isGiant) {
                            resolvedCubItemId = Number(cub.giantCubItemId) || id;
                        }
                        return {
                            animal: cub.animal, animalId: Number(cub.animalId),
                            cubItemId: resolvedCubItemId
                        };
                    }
                }
                return cubsById[id];
            }
        };
    }

    function normalizeHusbandryType(value) {
        var raw = value == null ? '' : String(value).trim();
        var type = Number(raw);
        if (type > 0 && Math.floor(type) === type) { return type; }
        var defs = state.mcConfigEnumDef || {};
        var types = defs.mcHusbandryType || {};
        var names = defs.mcHusbandryTypeStr || {};
        if (Number(types[raw]) > 0) { return Number(types[raw]); }
        var name = raw.toLowerCase();
        var key = Object.keys(names).find(function (k) {
            return Number(k) > 0 && String(names[k]).trim().toLowerCase() === name;
        });
        if (key) { return Number(key); }
        if (/coop|禽/.test(name)) { return Number(types.HUSBANDRYTYPE_COOP) || 1; }
        if (/shed|畜/.test(name)) { return Number(types.HUSBANDRYTYPE_SHED) || 2; }
        return 0;
    }

    function ranchAcceptsAnimal(ranch, animal, getAnimal) {
        var type = Number(ranch.husbandryType);
        var value = animal && animal.husbandry_type;
        if (value == null || String(value).trim() === '') { return false; }
        var candidateType = normalizeHusbandryType(value);
        if (type > 0 && candidateType > 0) { return type === candidateType; }
        var existingTypes = (ranch.animals || []).map(function (a) {
            var cfg = getAnimal(a.animalId);
            return cfg && cfg.husbandry_type;
        }).filter(function (v) { return v != null && String(v).trim() !== ''; });
        return existingTypes.length > 0 && existingTypes.every(function (v) {
            return String(v).trim().toLowerCase() === String(value).trim().toLowerCase() ||
                (candidateType > 0 && normalizeHusbandryType(v) === candidateType);
        });
    }

    function freeRanchSlots(ranch) {
        return Math.max(0, ranch.capacity - (ranch.animals || []).length);
    }

    function* ranchPlaceAnimals(ranches, summary, hostGid) {
        var targets = ranches.filter(function (r) { return r.ranchInstId > 0 && freeRanchSlots(r) > 0; });
        if (!targets.length) { return; }
        yield* ensurePastureConfigs();
        var resolver = makeCubResolver();
        var bagMap = yield loadBagMap(SCENE_BIG_FARM);
        var catalog;
        for (var i = 0; i < targets.length && !state.tripped; i++) {
            var ranch = targets[i], free = freeRanchSlots(ranch), items = [];
            function compatible(cub) {
                return cub && ranchAcceptsAnimal(ranch, cub.animal, resolver.getAnimal);
            }
            function allocate(cub, count) {
                for (var n = 0; n < count; n++) {
                    items.push({ ranch_inst_id: ranch.ranchInstId, animal_id: cub.animalId, cub_item_id: cub.cubItemId || 0 });
                }
                free -= count;
            }
            var bagIds = Object.keys(bagMap).sort(function (a, b) { return Number(a) - Number(b); });
            for (var j = 0; j < bagIds.length && free > 0; j++) {
                var id = bagIds[j];
                if (!(bagMap[id] > 0)) { continue; }
                var cub = resolver.resolveCub(Number(id));
                if (!compatible(cub)) { continue; }
                var used = Math.min(free, bagMap[id]);
                allocate(cub, used);
                bagMap[id] -= used;
            }
            if (free > 0) {
                if (!catalog) {
                    catalog = yield loadShopCatalog(SCENE_BIG_FARM, SHOP_TYPE_CUB);
                    catalog.forEach(function (c) { c.cub = resolver.resolveCub(c.itemId); });
                    catalog.sort(byHighestPrice);
                }
                var best = catalog.find(function (c) { return canBuy(c) && compatible(c.cub); });
                if (best) {
                    var want = Math.min(free, remainLimit(best));
                    var buy = yield act('购买牧场幼崽 goods=' + best.goodsId + ' 价格=' + best.price + ' x' + want,
                        SVC.shop, 'BuyGoods', ENC.buyGoods(best.goodsId, want, best.price), DEC.buyGoods);
                    if (buy.ok) {
                        best.boughtNum += want;
                        allocate(best.cub, want);
                    }
                }
            }
            if (!items.length) {
                warn('棚舍 ' + ranch.ranchInstId + '（畜牧类型 ' + ranch.husbandryType + '）无可确认兼容的幼崽，跳过补养');
                continue;
            }
            if (state.tripped) { return; }
            var result = yield act('牧场补养 x' + items.length + '（棚舍 ' + ranch.ranchInstId + '）',
                SVC.animal, 'PlaceAnimal', ENC.placeAnimal(items), DEC.placeAnimal);
            if (result.ok) {
                var data = result.data || {};
                var updated = (data.ranches || []).find(function (r) { return r.ranchInstId === ranch.ranchInstId; });
                var ops = (data.opResults || []).filter(function (op) { return op.ranchInstId === ranch.ranchInstId; });
                var placed = updated ? Math.max(0, updated.animals.length - ranch.animals.length) :
                    ((data.opResults || []).length ? ops.length : items.length);
                placed = Math.min(placed, items.length);
                summary.ranchPlaced += placed;
                log('棚舍 ' + ranch.ranchInstId + ' 补养完成：' + placed + '/' + items.length + ' 只');
            }
        }
    }

    function* ranchFeed(ranches, summary, hostGid, cellFeedMachines) {
        var cfg = state.cfg;
        // 1) 对缺草动物使用饲料桶喂食
        var hungry = [];
        for (var i = 0; i < ranches.length; i++) {
            var animals = ranches[i].animals || [];
            for (var a = 0; a < animals.length; a++) {
                var an = animals[a];
                if (an.canFeed && an.grassBlocked) {
                    hungry.push({ ranch_inst_id: ranches[i].ranchInstId, animal_inst_id: an.animalInstId });
                }
            }
        }
        if (hungry.length) {
            var fr = yield act('喂食动物 x' + hungry.length, SVC.animal, 'FeedAnimal',
                ENC.feedAnimal(hungry, BUCKET_ORGANIC), DEC.ranchChange);
            if (fr.ok) { summary.ranchFed += hungry.length; }
        } else {
            log('牧场暂无需要喂食的动物');
        }

        if (state.tripped) { return; }
        // 2) 草料机添草（优先复用 AllCells 返回的草料机详情，缺失时回退 GetBuildingList + GetFacilityDetail）
        if (cellFeedMachines && cellFeedMachines.length) {
            for (var fi = 0; fi < cellFeedMachines.length && !state.tripped; fi++) {
                var fmEntry = cellFeedMachines[fi];
                var fmInstId = fmEntry && fmEntry.instanceId;
                var fmData = fmEntry && fmEntry.feedMachine;
                if (!fmInstId || !fmData || fmData.isOwner === false) { continue; }
                var fmNeedFeed = fmData.status === 1 || fmData.status === 2 || fmData.feedCount <= 0;
                if (!fmNeedFeed) {
                    log('草料机状态正常（余量 ' + fmData.feedCount + '），无需添草');
                    continue;
                }
                var fmAdd = yield act('草料机添草 x' + (cfg.addFeedCount || 10), SVC.feedMachine, 'AddFeed',
                    ENC.addFeed(fmInstId, cfg.addFeedCount || 10, false, 0), DEC.addFeed);
                if (fmAdd.ok) {
                    if (state.roundChanges) { addUniqueId(state.roundChanges.feedMachineIds, fmInstId); }
                    summary.ranchGrass += (cfg.addFeedCount || 10);
                }
            }
            return;
        }

        var bl = yield rpc(SVC.homestead, 'GetBuildingList', ENC.empty(), DEC.buildingList, '读取牧场建筑');
        if (!bl.ok || !bl.data) { return; }
        var buildings = (bl.data.items || []).slice(0, 12);
        var handled = 0;
        for (var b = 0; b < buildings.length && handled < 2 && !state.tripped; b++) {
            var instId = buildings[b].instId;
            if (!instId) { continue; }
            var fd = yield rpc(SVC.homestead, 'GetFacilityDetail', ENC.facilityDetail(instId, hostGid || 0), DEC.facilityDetail, '探测草料机');
            if (!fd.ok || !fd.data || !fd.data.feedMachine) { continue; }
            var fm = fd.data.feedMachine;
            if (fm.isOwner === false) { continue; }
            var needFeed = fm.status === 1 || fm.status === 2 || fm.feedCount <= 0;
            if (!needFeed) {
                log('草料机状态正常（余量 ' + fm.feedCount + '），无需添草');
                handled++;
                continue;
            }
            var add = yield act('草料机添草 x' + (cfg.addFeedCount || 10), SVC.feedMachine, 'AddFeed',
                ENC.addFeed(instId, cfg.addFeedCount || 10, false, 0), DEC.addFeed);
            if (add.ok) {
                if (state.roundChanges) { addUniqueId(state.roundChanges.feedMachineIds, instId); }
                summary.ranchGrass += (cfg.addFeedCount || 10);
                handled++;
            }
        }
    }

    // ---------------------------------------------------------------------
    // 11. 福利
    // ---------------------------------------------------------------------
    var MALL_SLOTS = [{ slotType: 1, sceneId: 1 }, { slotType: 5, sceneId: 1 }, { slotType: 6, sceneId: 2 }];

    function* claimMallDailyFree(summary) {
        var attempted = Object.create(null);
        for (var i = 0; i < MALL_SLOTS.length && !state.tripped; i++) {
            var slot = MALL_SLOTS[i];
            var list = yield rpc(SVC.mall, 'GetMallListBySlotType', ENC.mallList(slot.slotType, slot.sceneId), DEC.mallList);
            if (!list.ok) { warn('读取福利商城 slot=' + slot.slotType + ' 失败：' + list.error); continue; }
            var products = list.data ? list.data.products : [];
            for (var j = 0; j < products.length && !state.tripped; j++) {
                var p = products[j];
                if (!(p.id > 0) || attempted[p.id] || p.isFree !== true || p.isAvailablePurchase !== true || p.adOnly || p.isOwned) {
                    continue;
                }
                attempted[p.id] = true;
                yield sleep(randInt(state.cfg.delayMin, state.cfg.delayMax));
                if (state.tripped) { return; }
                var claim = yield rpc(SVC.mall, 'Purchase', ENC.purchase(p.id), DEC.purchase);
                if (claim.ok && (!claim.data || claim.data.success !== false)) {
                    markRoundChange('Purchase');
                    summary.mallFree++;
                    log('领取商城免费福利 id=' + p.id + (p.name ? '（' + p.name + '）' : ''));
                } else { warn('领取商城免费福利 id=' + p.id + ' 失败：' + (claim.error || '商城未确认领取')); }
            }
        }
    }

    function todayStr() {
        var d = new Date();
        return d.getFullYear() + '-' + ('0' + (d.getMonth() + 1)).slice(-2) + '-' + ('0' + d.getDate()).slice(-2);
    }

    function hasClaimedShareInModel() {
        return state.moduleIds.some(function (id) {
            var ns = state.modules[id];
            return [ns.GlobalData, ns.default, ns].some(function (globalData) {
                var model = globalData && globalData.selfModel;
                var infos = model && model.shareInfos;
                var share = infos && (typeof infos.get === 'function' ? infos.get(DAY_SHARE_ID) : infos[DAY_SHARE_ID]);
                return !!(share && (share.is_claimed === true || share.is_claimed === 1 || share.isClaimed === true));
            });
        });
    }

    function getValidShareDocId() {
        var rows = getAllTableRows(getTable('ShareDoc'));
        var doc = rows.find(function (row) { return row && Number(row.id) > 0 && Number(row.abandon) !== 1; });
        return doc ? Number(doc.id) : 0;
    }

    function* reportSelfShare(shareId, sharedSet) {
        var sid = shareId || DAY_SHARE_ID;
        if (sharedSet) {
            if (typeof sharedSet.has === 'function') {
                if (sharedSet.has(sid)) { return false; }
                sharedSet.add(sid);
            } else {
                if (sharedSet[sid]) { return false; }
                sharedSet[sid] = true;
            }
        }
        var docId = getValidShareDocId();
        var selfGid = resolveHostGid();
        var params = selfGid > 0 ? [selfGid] : null;
        var res = yield* optionalCall(SVC.share, 'ReportShare', ENC.reportShare(sid, docId, params, SHARE_CHANNEL_PRIVATE));
        if (res) {
            log('已上报自发分享 shareId=' + sid + (selfGid > 0 ? ' (仅自己)' : ''));
            return true;
        }
        return false;
    }

    function* claimDailyShare(summary) {
        if (state.lastShareClaimDay === todayStr() || hasClaimedShareInModel()) { return; }
        var check = yield rpc(SVC.share, 'CheckCanShare', ENC.empty(), DEC.checkCanShare);
        if (!check.ok) { warn('检查每日分享失败：' + check.error); return; }
        if (!check.data || !check.data.canShare) {
            state.lastShareClaimDay = todayStr();
            log('今日首次分享奖励已领取');
            return;
        }
        if (state.tripped) { return; }
        var docId = getValidShareDocId();
        var report = yield rpc(SVC.share, 'ReportShare', ENC.reportShare(DAY_SHARE_ID, docId), null);
        if (!report.ok) { warn('上报每日分享失败：' + report.error); return; }
        yield sleep(randInt(state.cfg.delayMin, state.cfg.delayMax));
        if (state.tripped) { return; }
        var claim = yield rpc(SVC.share, 'ClaimShareReward', ENC.claimShare(DAY_SHARE_ID), DEC.claimShare);
        if (!claim.ok) { warn('领取每日分享奖励失败：' + claim.error); return; }
        state.lastShareClaimDay = todayStr();
        markRoundChange('ClaimShareReward');
        summary.shareClaimed++;
        log('领取每日首次分享奖励：' + (claim.data ? claim.data.rewards.length : 0) + ' 项物品');
    }

    function* mysteryShopCycle(summary) {
        var res = yield rpc(SVC.mysteryShop, 'GetActiveNPC', ENC.empty(), DEC.activeNPC);
        if (!res.ok) { warn('查询神秘商人失败：' + res.error); return; }
        if (!res.data || !res.data.present) { return; }
        var seen = Object.create(null);
        var cards = res.data.cards.filter(function (c) {
            if (c.purchased || !(c.goodsId > 0) || seen[c.goodsId]) { return false; }
            seen[c.goodsId] = true;
            return true;
        });
        if (!cards.length) { log('神秘商人在场，但商品已全部买完'); return; }
        for (var i = 0; i < cards.length && !state.tripped; i++) {
            var card = cards[i];
            yield sleep(randInt(state.cfg.delayMin, state.cfg.delayMax));
            if (state.tripped) { return; }
            var buy = yield rpc(SVC.mysteryShop, 'Buy', ENC.mysteryBuy(card.goodsId), DEC.mysteryBuy);
            if (buy.ok) {
                markRoundChange('Buy');
                summary.mysteryBought++;
                log('购买神秘商人商品 goods=' + card.goodsId + ' (物品 ' + card.itemId + ' x' + card.count + ')');
            } else { warn('购买神秘商人商品 goods=' + card.goodsId + ' 失败：' + buy.error); }
        }
    }

    // Optional calls never reset or increment the home circuit breaker.
    function* optionalCall(service, method, writer) {
        var payload = writer && typeof writer.finish === 'function' ? writer.finish() : (writer || ENC.empty());
        var result = yield rpc(service, method, payload, PB.parse, method);
        if (!result.ok) { warn(method + ' 跳过：' + result.error); return null; }
        return result.data || {};
    }

    function isActivityActive(head, nowMs, isSummary) {
        if (!head) { return false; }
        if (!isSummary && head.status !== 1 && head.status !== 3) { return false; }
        if (head.startTime > 0 && toEpochMs(head.startTime) > nowMs) { return false; }
        if (head.endTime > 0 && toEpochMs(head.endTime) <= nowMs) { return false; }
        return true;
    }

    function decodeActivityHead(m) {
        if (!m) { return null; }
        return {
            id: PB.int(m, 1),
            groupId: PB.int(m, 2),
            type: PB.int(m, 3),
            name: PB.str(m, 4),
            desc: PB.str(m, 5),
            startTime: PB.int(m, 6),
            endTime: PB.int(m, 7),
            clientId: PB.int(m, 8),
            status: PB.int(m, 20),
            hasRedDot: PB.bool(m, 23)
        };
    }

    function decodeActivitySummary(m) {
        if (!m) { return null; }
        return {
            id: PB.int(m, 1),
            name: PB.str(m, 2),
            startTime: PB.int(m, 3),
            endTime: PB.int(m, 4)
        };
    }

    function detectActivityBody(actData) {
        if (!actData) { return { bodyTag: 0, body: null }; }
        var keys = Object.keys(actData);
        for (var i = 0; i < keys.length; i++) {
            var tag = Number(keys[i]);
            if (tag >= 100) {
                var list = actData[keys[i]];
                for (var j = list.length - 1; j >= 0; j--) {
                    if (list[j].w === 2) {
                        return { bodyTag: tag, body: PB.parse(list[j].v) };
                    }
                }
            }
        }
        return { bodyTag: 0, body: null };
    }

    function decodeActivityChild(m) {
        var head = decodeActivityHead(PB.sub(m, 1));
        var detected = detectActivityBody(m);
        var supported = SUPPORTED_ACTIVITY_BODY_TAGS.indexOf(detected.bodyTag) >= 0;
        var noAuto = NO_AUTO_ACTIVITY_BODY_TAGS.indexOf(detected.bodyTag) >= 0;
        return {
            head: head,
            bodyTag: detected.bodyTag,
            bodyName: ACTIVITY_BODY_NAMES[detected.bodyTag] || '',
            supported: supported,
            noAuto: noAuto,
            body: detected.body
        };
    }

    function* operateActivity(activityId, cmd, fieldTag, payloadWriter, summary, desc, bodyTag) {
        if (state.tripped || !state.cfg.welfare.autoActivity) { return null; }
        yield sleep(randInt(state.cfg.delayMin, state.cfg.delayMax));
        if (state.tripped || !state.cfg.welfare.autoActivity) { return null; }
        var w = new PB.Writer().int(1, activityId).int(2, cmd);
        if (fieldTag > 0) {
            var payloadBytes = payloadWriter
                ? (typeof payloadWriter.finish === 'function' ? payloadWriter.finish() : payloadWriter)
                : new Uint8Array(0);
            w.tag(fieldTag, 2).varint(payloadBytes.length).raw(payloadBytes);
        }
        var result = yield rpc(SVC.activity, 'Operate', w.finish(), PB.parse, 'Operate');
        if (!result.ok) {
            warn('活动操作跳过 activityId=' + activityId + ' cmd=' + cmd + ' bodyTag=' + (bodyTag || 0) +
                (desc ? '（' + desc + '）' : '') + '：' + result.error);
            return null;
        }
        markRoundChange('ActivityOperate');
        if (summary) { summary.activityClaimed++; }
        log('活动领奖 id=' + activityId + ' cmd=' + cmd + (desc ? '（' + desc + '）' : ''));
        return result.data || {};
    }

    function* claimSingleActivity(item, summary, sharedSet) {
        var actId = item.head.id;
        if (!(actId > 0)) { return; }
        var bodyTag = item.bodyTag;
        var body = item.body;
        var name = item.head.name || item.bodyName || String(bodyTag);

        if (bodyTag === 102) { // shop (100% free items ONLY)
            var shopGoods = PB.list(body, 1);
            var shopClaimed = 0;
            for (var sgi = 0; sgi < shopGoods.length && shopClaimed < 5 && !state.tripped; sgi++) {
                var g = shopGoods[sgi];
                var goodsId = PB.int(g, 1);
                if (!(goodsId > 0)) { continue; }
                if (PB.bool(g, 17) || PB.bool(g, 18)) { continue; }
                if (PB.int(g, 9) > 0) { continue; }
                var purchaseLimit = PB.int(g, 4);
                var purchasedCount = PB.int(g, 5);
                if (purchaseLimit > 0 && purchasedCount >= purchaseLimit) { continue; }
                if (PB.list(g, 2).length === 0) { continue; }
                var condHints = PB.list(g, 13);
                if (condHints.some(function (ch) { return !PB.bool(ch, 3); })) { continue; }
                var costs = PB.list(g, 3);
                if (costs.some(function (c) { return PB.int(c, 2) > 0; })) { continue; }
                shopClaimed++;
                yield* operateActivity(actId, 1, 101, new PB.Writer().int(1, goodsId).int(2, 1), summary, name + '·免费礼包', bodyTag);
            }
        } else if (bodyTag === 103) { // daily_signin
            if (!PB.bool(body, 1)) {
                var rewards = PB.list(body, 2);
                var rewardId = 0;
                for (var ri = 0; ri < rewards.length; ri++) {
                    var rid = PB.int(rewards[ri], 1);
                    if (rid > 0) { rewardId = rid; break; }
                }
                if (rewardId > 0) {
                    yield* operateActivity(actId, 4, 103, new PB.Writer().int(1, rewardId), summary, name, bodyTag);
                }
            }
        } else if (bodyTag === 105) { // lottery (FREE draws ONLY, paid_count = 0)
            var freeRemaining = PB.int(body, 1);
            if (freeRemaining > 0) {
                var freeDrawCount = Math.min(freeRemaining, 5);
                yield* operateActivity(actId, 9, 107, new PB.Writer().int(1, freeDrawCount).int(2, 0), summary, name + '·免费抽奖', bodyTag);
            }
        } else if (bodyTag === 109) { // friend_recall
            if (PB.int(body, 5) > 0) {
                yield* operateActivity(actId, 19, 117, null, summary, name + '·召回奖励', bodyTag);
            }
            if (PB.int(body, 15) > 0) {
                yield* operateActivity(actId, 20, 118, null, summary, name + '·回归礼', bodyTag);
            }
        } else if (bodyTag === 123) { // newbie_open
            var days = PB.list(body, 4);
            if (days.some(function (d) { return PB.int(d, 2) === 2; })) {
                yield* operateActivity(actId, 77, 175, null, summary, name, bodyTag);
            }
        } else if (bodyTag === 119) { // wish_sign
            var remaining = PB.int(body, 1);
            var pending = PB.sub(body, 3);
            var pendingId = pending ? PB.int(pending, 1) : 0;
            if (pending && PB.int(pending, 2) > 0 && pendingId > 0) {
                yield* operateActivity(actId, 52, 152, new PB.Writer().int(1, pendingId), summary, name, bodyTag);
            } else if (remaining > 0) {
                var drawn = yield* operateActivity(actId, 51, 151, new PB.Writer().int(1, 1), summary, name + '·抽签', bodyTag);
                if (drawn) {
                    yield* operateActivity(actId, 52, 152, new PB.Writer().int(1, 1), summary, name + '·领奖', bodyTag);
                }
            }
        } else if (bodyTag === 124) { // task
            var tasks = PB.list(body, 1);
            var tiers = PB.list(body, 3);
            for (var ti = 0; ti < tasks.length && !state.tripped; ti++) {
                var t = tasks[ti];
                if (PB.int(t, 4) === 1 && SHARE_TASK_RE.test(PB.str(t, 6))) {
                    yield* reportSelfShare(DAY_SHARE_ID, sharedSet);
                }
            }
            for (var ti2 = 0; ti2 < tasks.length && !state.tripped; ti2++) {
                var t2 = tasks[ti2];
                if (PB.int(t2, 4) === 2) {
                    yield* operateActivity(actId, 82, 182, new PB.Writer().int(1, PB.int(t2, 1)), summary, name + '·任务', bodyTag);
                }
            }
            for (var tri = 0; tri < tiers.length && !state.tripped; tri++) {
                var tier = tiers[tri];
                if (PB.int(tier, 4) === 2) {
                    yield* operateActivity(actId, 83, 183, new PB.Writer().int(1, PB.int(tier, 1)), summary, name + '·阶段', bodyTag);
                }
            }
        } else if (bodyTag === 126) { // global_count
            var gcTiers = PB.list(body, 2);
            for (var gci = 0; gci < gcTiers.length && !state.tripped; gci++) {
                var gct = gcTiers[gci];
                if (PB.int(gct, 4) === 2) {
                    yield* operateActivity(actId, 85, 185, new PB.Writer().int(1, PB.int(gct, 1)), summary, name, bodyTag);
                }
            }
        } else if (bodyTag === 112) { // progress_reward
            if (!PB.bool(body, 4)) {
                var steps = PB.list(body, 2);
                for (var pi = 0; pi < steps.length && !state.tripped; pi++) {
                    var step = steps[pi];
                    if (PB.int(step, 4) === 2 && !PB.bool(step, 5)) {
                        yield* operateActivity(actId, 25, 125, new PB.Writer().int(1, PB.int(step, 1)), summary, name, bodyTag);
                    }
                }
            }
        } else if (bodyTag === 110) { // mega_event
            if (item.head.hasRedDot) {
                yield* operateActivity(actId, 21, 119, null, summary, name, bodyTag);
            }
        } else if (bodyTag === 122) { // growth_fund (flat tiers + grouped tracks; NEVER unlock/buy_exp/buy_offer)
            var unlocked = PB.bool(body, 1);
            var claimedTierIds = Object.create(null);
            var gfTiers = PB.list(body, 3);
            for (var gfi = 0; gfi < gfTiers.length && !state.tripped; gfi++) {
                var gft = gfTiers[gfi];
                var gfTierId = PB.int(gft, 1);
                if (!(gfTierId > 0) || claimedTierIds[gfTierId]) { continue; }
                var gfConds = PB.list(gft, 2);
                var gfState = PB.int(gft, 4);
                var isReached = PB.bool(gft, 9) || PB.bool(gft, 10) ||
                    (gfConds.length > 0
                        ? gfConds.every(function (c) { return PB.bool(c, 4); })
                        : (gfState === 2 || gfState === 3));
                var freeAvail = isReached && PB.list(gft, 5).length > 0 && !PB.bool(gft, 6);
                var paidAvail = unlocked && isReached && PB.list(gft, 3).length > 0 && !PB.bool(gft, 7);
                if (freeAvail || paidAvail || PB.bool(gft, 10)) {
                    claimedTierIds[gfTierId] = true;
                    yield* operateActivity(actId, 76, 200, new PB.Writer().int(1, gfTierId), summary, name, bodyTag);
                }
            }
            var gfGroups = PB.list(body, 10);
            for (var ggi = 0; ggi < gfGroups.length && !state.tripped; ggi++) {
                var gg = gfGroups[ggi];
                var gGroupId = PB.int(gg, 1);
                var gUnlocked = PB.bool(gg, 2);
                var isActive = (gGroupId === 1 || gUnlocked);
                if (!isActive) { continue; }
                var gTiers = PB.list(gg, 3);
                for (var gti = 0; gti < gTiers.length && !state.tripped; gti++) {
                    var gt = gTiers[gti];
                    var gtId = PB.int(gt, 1);
                    if (!(gtId > 0) || claimedTierIds[gtId]) { continue; }
                    var gtReached = PB.bool(gt, 9) || PB.bool(gt, 10);
                    var gtPaidAvail = PB.list(gt, 3).length > 0 && !PB.bool(gt, 7);
                    var gtFreeAvail = PB.list(gt, 5).length > 0 && !PB.bool(gt, 6);
                    if ((gtReached && (gtPaidAvail || gtFreeAvail)) || PB.bool(gt, 10)) {
                        claimedTierIds[gtId] = true;
                        yield* operateActivity(actId, 76, 200, new PB.Writer().int(1, gtId), summary, name, bodyTag);
                    }
                }
            }
        } else if (bodyTag === 120) { // share_reward
            var sum = PB.sub(body, 1);
            var daily = sum && PB.sub(sum, 3);
            var milestones = sum ? PB.list(sum, 5) : [];
            var firstShareReward = sum ? PB.int(sum, 7) : 0;
            var redDots = sum && PB.sub(sum, 8);
            if (daily && !PB.bool(daily, 2) && (firstShareReward > 0 || (redDots && PB.bool(redDots, 4)))) {
                yield* operateActivity(actId, 70, 153, null, summary, name + '·每日分享', bodyTag);
            }
            if (daily && !PB.bool(daily, 3)) {
                yield* operateActivity(actId, 74, 157, null, summary, name + '·每日领奖', bodyTag);
            }
            if (milestones.some(function (m) { return PB.int(m, 4) === 2; })) {
                yield* operateActivity(actId, 71, 154, null, summary, name + '·里程碑', bodyTag);
            }
        } else if (bodyTag === 116) { // charity_flower
            var shareStatus = PB.int(body, 6);
            var personal = PB.list(body, 9);
            if (shareStatus === 1 || shareStatus === 2) {
                yield* operateActivity(actId, 35, 134, null, summary, name + '·分享', bodyTag);
            }
            for (var cfi = 0; cfi < personal.length && !state.tripped; cfi++) {
                var pr = personal[cfi];
                if (PB.bool(pr, 3) && !PB.bool(pr, 4)) {
                    yield* operateActivity(actId, 37, 136, new PB.Writer().int(1, PB.int(pr, 1)), summary, name + '·个人奖励', bodyTag);
                }
            }
        } else if (bodyTag === 130) { // maple_market
            var mmDaily = PB.sub(body, 1);
            var red = PB.sub(body, 4);
            if (mmDaily && !PB.bool(mmDaily, 1)) {
                yield* operateActivity(actId, 91, 191, null, summary, name + '·每日1', bodyTag);
            }
            if (mmDaily && !PB.bool(mmDaily, 2)) {
                yield* operateActivity(actId, 98, 198, null, summary, name + '·每日2', bodyTag);
            }
            if (red && PB.bool(red, 6)) {
                yield* operateActivity(actId, 99, 199, null, summary, name + '·红包', bodyTag);
            }
        } else if (bodyTag === 125) { // invite_friend
            var invTiers = PB.list(body, 1);
            for (var ii = 0; ii < invTiers.length && !state.tripped; ii++) {
                var it = invTiers[ii];
                if (PB.int(it, 4) === 2) {
                    yield* operateActivity(actId, 84, 184, new PB.Writer().int(1, PB.int(it, 1)), summary, name, bodyTag);
                }
            }
        } else if (bodyTag === 131) { // invite_gift
            var giftTiers = PB.list(body, 2);
            var claimableTierIds = [];
            for (var igi = 0; igi < giftTiers.length; igi++) {
                var gtItem = giftTiers[igi];
                var gtTierId = PB.int(gtItem, 1);
                if (PB.int(gtItem, 4) === 2 && gtTierId > 0) {
                    addUniqueId(claimableTierIds, gtTierId);
                }
            }
            if (claimableTierIds.length) {
                yield* operateActivity(actId, 110, 210, new PB.Writer().packedIntList(1, claimableTierIds), summary, name, bodyTag);
            }
            var myInviteeType = PB.int(body, 4);
            if (!state.tripped && myInviteeType > 0) {
                var giftConds = PB.list(body, 3);
                var canClaimSelf = giftConds.some(function (c) {
                    return PB.int(c, 1) === myInviteeType && !PB.bool(c, 6) && PB.list(c, 3).length > 0;
                });
                if (canClaimSelf) {
                    yield* operateActivity(actId, 112, 212, new PB.Writer(), summary, name + '·福利礼', bodyTag);
                }
            }
        } else if (bodyTag === 134) { // report (AnnualReport)
            var reportRewards = PB.list(body, 3);
            for (var rri = 0; rri < reportRewards.length && !state.tripped; rri++) {
                var rrw = reportRewards[rri];
                var rrwId = PB.int(rrw, 1);
                if (rrwId > 0 && !PB.bool(rrw, 3)) {
                    yield* operateActivity(actId, 124, 237, new PB.Writer().int(1, rrwId), summary, name + '·年度报告', bodyTag);
                }
            }
        }
    }

    function* activityCycle(summary, sharedSet) {
        var nowMs = ts();
        var getGroupCount = 0;
        var fetchedGroupIds = Object.create(null);
        var scenes = [];
        var activeChildren = [];
        var seenChildIds = Object.create(null);
        var shareSeen = sharedSet || Object.create(null);

        function recordActiveChildren(groupHead, children) {
            if (!groupHead || !isActivityActive(groupHead, nowMs, false)) { return; }
            for (var ci = 0; ci < children.length; ci++) {
                var child = children[ci];
                if (!child.head || !isActivityActive(child.head, nowMs, false)) { continue; }
                var cid = String(child.head.id);
                if (child.head.id > 0 && !seenChildIds[cid]) {
                    seenChildIds[cid] = true;
                    activeChildren.push(child);
                }
            }
        }

        var ACTIVITY_SCENES = [SCENE_OLD_FARM, SCENE_BIG_FARM, SCENE_RESTAURANT];
        for (var si = 0; si < ACTIVITY_SCENES.length && !state.tripped; si++) {
            var sceneId = ACTIVITY_SCENES[si];
            var reply = yield* optionalCall(SVC.activity, 'List', new PB.Writer().int(1, sceneId));
            if (!reply) { continue; }
            var rawGroups = PB.list(reply, 1);
            var rawSummaries = PB.list(reply, 2);
            var groups = [];
            var knownGroupIds = Object.create(null);
            var knownActIds = Object.create(null);

            function markGroupKnown(groupHead, children) {
                if (groupHead) {
                    if (groupHead.id > 0) {
                        knownGroupIds[String(groupHead.id)] = true;
                        knownActIds[String(groupHead.id)] = true;
                    }
                    if (groupHead.groupId > 0) {
                        knownGroupIds[String(groupHead.groupId)] = true;
                    }
                }
                for (var mi = 0; mi < children.length; mi++) {
                    var ch = children[mi] && children[mi].head;
                    if (!ch) { continue; }
                    if (ch.id > 0) { knownActIds[String(ch.id)] = true; }
                    if (ch.groupId > 0) { knownGroupIds[String(ch.groupId)] = true; }
                }
            }

            for (var gi = 0; gi < rawGroups.length && !state.tripped; gi++) {
                var rawGroup = rawGroups[gi];
                var groupHead = decodeActivityHead(PB.sub(rawGroup, 1));
                if (!groupHead) { continue; }
                var rawChildren = PB.list(rawGroup, 2);
                var children = rawChildren.map(decodeActivityChild);
                var needGroupFetch = !children.length || children.some(function (ch) {
                    return ch && ch.head && isActivityActive(ch.head, nowMs, false) && !ch.body &&
                        ch.head.type !== 1 && ch.head.type !== 5;
                });
                if (needGroupFetch && isActivityActive(groupHead, nowMs, false) && getGroupCount < 24) {
                    var targetGroupId = groupHead.groupId || groupHead.id;
                    if (targetGroupId > 0 && !fetchedGroupIds[String(targetGroupId)]) {
                        fetchedGroupIds[String(targetGroupId)] = true;
                        getGroupCount++;
                        var groupReply = yield* optionalCall(SVC.activity, 'GetGroup', new PB.Writer().int(1, targetGroupId));
                        var fetchedGroup = groupReply && PB.sub(groupReply, 1);
                        if (fetchedGroup) {
                            var fetchedChildren = PB.list(fetchedGroup, 2);
                            if (fetchedChildren.length) {
                                children = fetchedChildren.map(decodeActivityChild);
                            }
                        }
                    }
                }
                groups.push({ head: groupHead, children: children });
                markGroupKnown(groupHead, children);
                recordActiveChildren(groupHead, children);
            }
            var allActivities = rawSummaries.map(decodeActivitySummary).filter(Boolean);
            var summaryCandidates = [];
            for (var pass = 0; pass < 2; pass++) {
                for (var sai = 0; sai < allActivities.length; sai++) {
                    var sa = allActivities[sai];
                    if (!isActivityActive(sa, nowMs, true)) { continue; }
                    var isGroupLike = (sa.groupId > 0) || (sa.type === 1 && sa.id > 0) || (sa.id > 0 && sa.id % 100 === 0);
                    if ((pass === 0) !== isGroupLike) { continue; }
                    summaryCandidates.push(sa);
                }
            }
            for (var sci = 0; sci < summaryCandidates.length && getGroupCount < 24 && !state.tripped; sci++) {
                var sumItem = summaryCandidates[sci];
                var targetId = sumItem.groupId > 0 ? sumItem.groupId : sumItem.id;
                if (!(targetId > 0)) { continue; }
                if (knownActIds[String(sumItem.id)] || knownGroupIds[String(targetId)] || fetchedGroupIds[String(targetId)]) {
                    continue;
                }
                fetchedGroupIds[String(targetId)] = true;
                getGroupCount++;
                var extraReply = yield* optionalCall(SVC.activity, 'GetGroup', new PB.Writer().int(1, targetId));
                var extraGroup = extraReply && PB.sub(extraReply, 1);
                var extraHead = extraGroup && decodeActivityHead(PB.sub(extraGroup, 1));
                if (!extraHead || !(extraHead.id > 0)) { continue; }
                var extraChildren = PB.list(extraGroup, 2).map(decodeActivityChild);
                if (!knownGroupIds[String(extraHead.id)]) {
                    groups.push({ head: extraHead, children: extraChildren });
                }
                markGroupKnown(extraHead, extraChildren);
                recordActiveChildren(extraHead, extraChildren);
            }
            scenes.push({ scene: sceneId, groups: groups, allActivities: allActivities });
        }

        if (state.cfg.activityMonitor === true && scenes.length) {
            var bridge = (G.__qqFarmBridge && typeof G.__qqFarmBridge.reportActivities === 'function')
                ? G.__qqFarmBridge
                : (G.bridge && typeof G.bridge.reportActivities === 'function' ? G.bridge : null);
            reportActivitySnapshot(scenes, bridge);
        }

        if (!state.cfg.welfare.autoActivity || state.tripped) { return; }

        for (var ai = 0; ai < activeChildren.length && !state.tripped && state.cfg.welfare.autoActivity; ai++) {
            var item = activeChildren[ai];
            if (!item.supported || !item.body) { continue; }
            yield* claimSingleActivity(item, summary, shareSeen);
        }
    }

    function decodeRareCard(m) {
        return {
            slot: PB.int(m, 1), itemId: PB.int(m, 2), itemCount: PB.int(m, 3),
            costItemId: PB.int(m, 4), unitPrice: PB.int(m, 5)
        };
    }

    function* rareShopGold() {
        // 普通背包未返回金币时，余额未知，不按零处理。
        var reply = yield* optionalCall(SVC.item, 'Bag', new PB.Writer());
        var bag = reply && PB.sub(reply, 1);
        if (!bag) { return null; }
        var items = decodeItems(bag, 1);
        for (var i = 0; i < items.length; i++) {
            if (items[i].id === CURRENCY_GOLD) { return items[i].count; }
        }
        return null;
    }

    function* rareShopCycle(summary) {
        var shopId = SHOP_TYPE_RARE_SEED;
        var info = yield* optionalCall(SVC.shop, 'RefreshShopInfo', new PB.Writer().int(1, shopId));
        if (!info) { return; }
        var version = PB.int(info, 1), cards = PB.list(info, 2).map(decodeRareCard);
        var gold;
        for (var i = 0; i < cards.length && !state.tripped; i++) {
            var card = cards[i], currency = card.costItemId, want = card.itemCount;
            if (!(want > 0) || !Number.isSafeInteger(want) || !Number.isSafeInteger(currency)) { continue; }
            if (currency === CURRENCY_DIAMOND || currency === CURRENCY_COUPON) { continue; }
            if (card.unitPrice > 0 && !(currency > 0)) { continue; }
            var paidGold = currency === CURRENCY_GOLD && card.unitPrice > 0;
            if (paidGold) {
                if (gold === undefined) { gold = yield* rareShopGold(); }
                if (gold !== null) { want = Math.min(want, Math.floor(gold / card.unitPrice)); }
                if (want <= 0) { log('稀有商店金币不足，跳过 slot=' + card.slot); continue; }
            }
            yield sleep(randInt(state.cfg.delayMin, state.cfg.delayMax));
            if (state.tripped || !state.cfg.welfare.rareShop) { return; }
            var request = new PB.Writer().int(1, shopId).int(2, version).int(3, card.slot).int(4, want);
            if (!(yield* optionalCall(SVC.shop, 'RefreshShopBuy', request))) { continue; }
            var cost = want * card.unitPrice;
            if (paidGold && gold !== null) { gold -= cost; }
            markRoundChange('RefreshShopBuy');
            summary.rareShopBought += want;
            log('稀有商店购买 slot=' + card.slot + ' itemId=' + card.itemId + ' 数量=' + want +
                ' 花费=' + cost + ' 货币=' + currency);
        }
    }

    function recordReward(summary, key, count) {
        if (count > 0) {
            summary[key] += count;
            state.roundChanges.bagChanged = true;
        }
    }

    function parseIntMap(msg, field) {
        var out = Object.create(null);
        var entries = PB.list(msg, field);
        for (var i = 0; i < entries.length; i++) {
            var k = PB.int(entries[i], 1);
            if (k > 0) { out[k] = PB.int(entries[i], 2); }
        }
        return out;
    }

    function parseTravelDogsState(tsMsg) {
        if (!tsMsg) { return { fatigue: Object.create(null), phase: Object.create(null), travelEndSec: 0 }; }
        return {
            fatigue: parseIntMap(tsMsg, 1),
            phase: parseIntMap(tsMsg, 2),
            travelEndSec: PB.int(tsMsg, 6)
        };
    }

    function hasPendingTravelSettle(travelSummary, dogsState) {
        var pending = PB.sub(travelSummary, 5);
        if (pending && (PB.list(pending, 4).length > 0 || PB.intList(pending, 3).length > 0 ||
            PB.intList(pending, 6).length > 0 || PB.intList(pending, 7).length > 0)) {
            return true;
        }
        var phaseKeys = Object.keys(dogsState.phase);
        for (var i = 0; i < phaseKeys.length; i++) {
            if (dogsState.phase[phaseKeys[i]] === 3) { return true; }
        }
        return false;
    }

    function decodeTravelGoods(travelSummary, nowMs) {
        return PB.list(travelSummary, 8).map(function (g) {
            var price = PB.int(g, 3);
            var discountPrice = PB.int(g, 11);
            var discountStart = toEpochMs(PB.int(g, 12));
            var discountEnd = toEpochMs(PB.int(g, 13));
            if (discountPrice > 0 && discountStart > 0 && discountEnd > 0 &&
                nowMs >= discountStart && nowMs <= discountEnd) {
                price = discountPrice;
            }
            return {
                goodsId: PB.int(g, 1),
                boughtNum: PB.int(g, 2),
                price: price,
                limitCount: PB.int(g, 4),
                unlocked: PB.bool(g, 5),
                itemId: PB.int(g, 6),
                itemCount: PB.int(g, 7)
            };
        });
    }

    function* claimCardBookProgressRewards(summary) {
        var cfg = state.cfg;
        var cbReply = yield* optionalCall(SVC.cardBook, 'GetCardBook', new PB.Writer().int(1, 1));
        if (!cbReply) { return; }
        var ownedCards = Object.create(null);
        PB.list(cbReply, 1).forEach(function (c) {
            var cid = PB.int(c, 1), cnt = PB.int(c, 2);
            if (cid > 0 && cnt > 0) { ownedCards[cid] = cnt; }
        });
        var claimedRewards = Object.create(null);
        PB.list(cbReply, 2).forEach(function (b) {
            PB.intList(b, 2).forEach(function (rid) {
                if (rid > 0) { claimedRewards[rid] = true; }
            });
        });

        var cardRows = getAllTableRows(getTable('Card'));
        var rewardRows = getAllTableRows(getTable('BookProgressReward'));
        if (!cardRows.length || !rewardRows.length) { return; }

        var bookOwnedCount = Object.create(null);
        var seenCardByBook = Object.create(null);
        for (var ci = 0; ci < cardRows.length; ci++) {
            var card = cardRows[ci];
            var cardId = Number(card && card.id) || 0;
            var bookId = Number(card && card.book_id) || 0;
            if (!(cardId > 0) || !(bookId > 0) || !(ownedCards[cardId] > 0)) { continue; }
            var key = bookId + ':' + cardId;
            if (!seenCardByBook[key]) {
                seenCardByBook[key] = true;
                bookOwnedCount[bookId] = (bookOwnedCount[bookId] || 0) + 1;
            }
        }

        var sortedRewards = rewardRows.slice().sort(function (a, b) {
            return (Number(a && a.required_unique_card_count) || 0) - (Number(b && b.required_unique_card_count) || 0) ||
                (Number(a && a.id) || 0) - (Number(b && b.id) || 0);
        });
        for (var ri = 0; ri < sortedRewards.length && !state.tripped && state.cfg.farm.petTravel; ri++) {
            var rw = sortedRewards[ri];
            var rwId = Number(rw && rw.id) || 0;
            var rwBookId = Number(rw && rw.book_id) || 0;
            var reqCount = Number(rw && rw.required_unique_card_count) || 0;
            if (!(rwId > 0) || !(rwBookId > 0) || !(reqCount > 0) || claimedRewards[rwId]) { continue; }
            if ((bookOwnedCount[rwBookId] || 0) < reqCount) { continue; }
            yield sleep(randInt(cfg.delayMin, cfg.delayMax));
            if (state.tripped || !state.cfg.farm.petTravel) { return; }
            var claimRes = yield* optionalCall(SVC.cardBook, 'ClaimBookProgressReward',
                new PB.Writer().int(1, rwId).int(2, rwBookId));
            if (claimRes) {
                claimedRewards[rwId] = true;
                var bookState = PB.sub(claimRes, 2);
                if (bookState) {
                    PB.intList(bookState, 2).forEach(function (rid) {
                        if (rid > 0) { claimedRewards[rid] = true; }
                    });
                }
                recordReward(summary, 'petTravelOps', 1);
                log('宠物出游：已领取卡册进度奖励 book=' + rwBookId + ' reward=' + rwId);
            }
        }
    }

    function* petTravelCycle(summary) {
        var cfg = state.cfg;
        // Step A: GetTravelInfo
        var infoReply = yield* optionalCall(SVC.travel, 'GetTravelInfo', new PB.Writer());
        var travelSummary = infoReply && PB.sub(infoReply, 1);
        if (!travelSummary) { return; }

        // Step B: ClaimInitialItem
        var initialItem = PB.sub(travelSummary, 10);
        if (initialItem && PB.bool(initialItem, 1) && !state.tripped && state.cfg.farm.petTravel) {
            yield sleep(randInt(cfg.delayMin, cfg.delayMax));
            if (state.tripped || !state.cfg.farm.petTravel) { return; }
            var initReply = yield* optionalCall(SVC.travel, 'ClaimInitialItem', new PB.Writer());
            if (initReply) {
                var nextSummary = PB.sub(initReply, 1);
                if (nextSummary) { travelSummary = nextSummary; }
                recordReward(summary, 'petTravelOps', 1);
                log('宠物出游：已领取初始行囊礼包');
            }
        }

        // Step C: ClaimSettle (归来结算)
        var dogsState = parseTravelDogsState(PB.sub(travelSummary, 2));
        if (hasPendingTravelSettle(travelSummary, dogsState) && !state.tripped && state.cfg.farm.petTravel) {
            yield sleep(randInt(cfg.delayMin, cfg.delayMax));
            if (state.tripped || !state.cfg.farm.petTravel) { return; }
            var settleReply = yield* optionalCall(SVC.travel, 'ClaimSettle', new PB.Writer());
            if (settleReply) {
                var settledSummary = PB.sub(settleReply, 1);
                if (settledSummary) {
                    travelSummary = settledSummary;
                    dogsState = parseTravelDogsState(PB.sub(travelSummary, 2));
                }
                recordReward(summary, 'petTravelOps', 1);
                log('宠物出游：已领取归来结算奖励');
            }
        }

        // Step D: ClaimLetter (领取旅行信件，单轮上限 10 封)
        var letters = PB.list(travelSummary, 9);
        var claimedLetters = 0;
        for (var li = 0; li < letters.length && claimedLetters < 10 && !state.tripped && state.cfg.farm.petTravel; li++) {
            var letterUid = PB.int(letters[li], 1);
            if (!(letterUid > 0)) { continue; }
            yield sleep(randInt(cfg.delayMin, cfg.delayMax));
            if (state.tripped || !state.cfg.farm.petTravel) { return; }
            var letterReply = yield* optionalCall(SVC.travel, 'ClaimLetter', new PB.Writer().int(1, letterUid));
            if (letterReply) {
                claimedLetters++;
                recordReward(summary, 'petTravelOps', 1);
                log('宠物出游：已领取旅行信件 uid=' + letterUid);
            }
        }

        // Step E: Auto-Dispatch Travel (派空闲非看家狗出游)
        if (!state.tripped && state.cfg.farm.petTravel) {
            var nowMs = ts();
            var nowSec = Math.floor(nowMs / 1000);
            var activePhase = 0;
            var phaseKeys = Object.keys(dogsState.phase);
            for (var pi = 0; pi < phaseKeys.length; pi++) {
                var ph = dogsState.phase[phaseKeys[pi]];
                if (ph === 1 || ph === 2 || ph === 3) { activePhase = ph; break; }
            }
            if (activePhase > 0) {
                if (activePhase === 2 && dogsState.travelEndSec > nowSec) {
                    log('宠物出游：狗狗正在出游中，剩余约 ' + formatRemain((dogsState.travelEndSec - nowSec) * 1000));
                } else {
                    log('宠物出游：已有狗狗处于准备/出游/待结算状态（phase=' + activePhase + '），跳过派发');
                }
            } else {
                var dogReply = yield* optionalCall(SVC.dog, 'GetDogInfo', new PB.Writer());
                var currentDeployedDogId = dogReply ? PB.int(dogReply, 2) : 0;
                var activatedDogIds = [];
                if (dogReply) {
                    PB.list(dogReply, 1).forEach(function (d) {
                        var did = PB.int(d, 1);
                        if (did > 0 && PB.bool(d, 7)) { addUniqueId(activatedDogIds, did); }
                    });
                }
                if (!activatedDogIds.length && state.dogManager) {
                    try {
                        var dm = (typeof state.dogManager.getInstance === 'function' ? state.dogManager.getInstance() : null) ||
                            state.dogManager.ins || state.dogManager;
                        if (dm) {
                            if (!currentDeployedDogId && Number(dm.currentDeployedDogId) > 0) {
                                currentDeployedDogId = Number(dm.currentDeployedDogId);
                            }
                            var clientDogs = dm.clientDogList || [];
                            for (var di = 0; di < clientDogs.length; di++) {
                                var cd = clientDogs[di];
                                var cdId = Number(cd && cd.id) || 0;
                                if (cdId > 0 && Number(cd.status) > 0) { addUniqueId(activatedDogIds, cdId); }
                            }
                        }
                    } catch (e) { }
                }

                var nonFatigued = activatedDogIds.filter(function (did) {
                    return (dogsState.fatigue[did] || 0) <= nowSec;
                });
                // Verified in TravelBagUI.onStartTravel: sending a guarding dog requires WithdrawDog first.
                // Never withdraw the user's guarding dog automatically; only dispatch idle non-guarding dogs.
                var idleDogs = nonFatigued.filter(function (did) { return did !== currentDeployedDogId; });
                var chosenDogId = idleDogs.length ? idleDogs[0] : 0;

                if (!(chosenDogId > 0)) {
                    if (!activatedDogIds.length) {
                        log('宠物出游：暂无已激活狗狗，跳过派发');
                    } else if (!nonFatigued.length) {
                        log('宠物出游：所有狗狗均在休息疲劳中，跳过派发');
                    } else {
                        log('宠物出游：当前仅看家狗（id=' + currentDeployedDogId + '）空闲，不自动下阵看家狗');
                    }
                } else {
                    var foodSet = Object.create(null);
                    var toySet = Object.create(null);
                    getAllTableRows(getTable('TravelFood')).forEach(function (r) {
                        var fid = Number(r && (r.food_id || r.id)) || 0;
                        if (fid > 0) { foodSet[fid] = true; }
                    });
                    getAllTableRows(getTable('TravelToy')).forEach(function (r) {
                        var tid = Number(r && (r.toy_id || r.id)) || 0;
                        if (tid > 0) { toySet[tid] = true; }
                    });

                    var goodsList = decodeTravelGoods(travelSummary, nowMs);
                    var priceByItem = Object.create(null);
                    for (var gi = 0; gi < goodsList.length; gi++) {
                        var g = goodsList[gi];
                        if (g.itemId > 0 && g.price > 0 && (!priceByItem[g.itemId] || g.price < priceByItem[g.itemId])) {
                            priceByItem[g.itemId] = g.price;
                        }
                    }

                    var bagItems = decodeItems(travelSummary, 7);
                    var ownedFoods = bagItems.filter(function (it) { return it.id > 0 && it.count > 0 && foodSet[it.id]; });
                    ownedFoods.sort(function (a, b) {
                        var pa = priceByItem[a.id] || Infinity;
                        var pb = priceByItem[b.id] || Infinity;
                        return pa - pb || a.id - b.id;
                    });
                    var foodId = ownedFoods.length ? ownedFoods[0].id : 0;

                    if (!(foodId > 0)) {
                        var goodsTable = getTable('Goods');
                        var goldFoods = goodsList.filter(function (g) {
                            if (!(g.goodsId > 0) || !(g.itemId > 0) || !g.unlocked || !foodSet[g.itemId]) { return false; }
                            if (g.limitCount > 0 && g.boughtNum >= g.limitCount) { return false; }
                            var goodsCfg = getTableRow(goodsTable, g.goodsId);
                            return !!(goodsCfg && Number(goodsCfg.price_id) === CURRENCY_GOLD);
                        });
                        goldFoods.sort(function (a, b) { return a.price - b.price || a.goodsId - b.goodsId; });
                        if (goldFoods.length && !state.tripped && state.cfg.farm.petTravel) {
                            var buyTarget = goldFoods[0];
                            yield sleep(randInt(cfg.delayMin, cfg.delayMax));
                            if (state.tripped || !state.cfg.farm.petTravel) { return; }
                            var buyReply = yield* optionalCall(SVC.travel, 'BuyGoods',
                                new PB.Writer().int(1, buyTarget.goodsId).int(2, 1));
                            if (buyReply) {
                                var postBuySummary = PB.sub(buyReply, 1);
                                if (postBuySummary) { travelSummary = postBuySummary; }
                                foodId = buyTarget.itemId;
                                recordReward(summary, 'petTravelOps', 1);
                                log('宠物出游：金币购买食物 goods=' + buyTarget.goodsId + ' item=' + foodId + ' 价格=' + buyTarget.price);
                            }
                        } else {
                            log('宠物出游：行囊无食物且无可购买的金币食物，跳过派发');
                        }
                    }

                    var latestBagItems = decodeItems(travelSummary, 7);
                    var ownedToys = latestBagItems.filter(function (it) { return it.id > 0 && it.count > 0 && toySet[it.id]; });
                    var toyId = ownedToys.length ? ownedToys[0].id : 0;

                    if (foodId > 0 && !state.tripped && state.cfg.farm.petTravel) {
                        var placeReq = new PB.Writer();
                        placeReq.message(1, new PB.Writer().int(1, foodId).int(2, 1));
                        if (toyId > 0) {
                            placeReq.message(2, new PB.Writer().int(1, toyId).int(2, 1));
                        }
                        placeReq.int(3, chosenDogId);
                        yield sleep(randInt(cfg.delayMin, cfg.delayMax));
                        if (state.tripped || !state.cfg.farm.petTravel) { return; }
                        var placeReply = yield* optionalCall(SVC.travel, 'PlaceItem', placeReq);
                        if (placeReply) {
                            recordReward(summary, 'petTravelOps', 1);
                            log('宠物出游：已派狗狗 ' + chosenDogId + ' 出游（食物 ' + foodId +
                                (toyId > 0 ? '，玩具 ' + toyId : '') + '）');
                        }
                    }
                }
            }
        }

        // Step F: CardBook progress rewards
        if (!state.tripped && state.cfg.farm.petTravel) {
            yield* claimCardBookProgressRewards(summary);
        }
    }

    function* mailCycle(summary) {
        var seen = Object.create(null);
        for (var scene = SCENE_OLD_FARM; scene <= SCENE_BIG_FARM; scene++) {
            for (var type = 1; type <= 2; type++) { // SYSTEM / PLAYER (daily)
                if (!state.cfg.welfare.claimMail) { return; }
                var query = new PB.Writer().int(1, type).int(2, scene);
                var inbox = yield* optionalCall(SVC.email, 'GetEmailList', query);
                var ids = [];
                PB.list(inbox, 1).forEach(function (preview) {
                    var id = PB.str(preview, 1);
                    var hasReward = PB.bool(preview, 5), isRead = PB.bool(preview, 4);
                    if (id && hasReward === true && !isRead && !seen[id]) {
                        seen[id] = true;
                        ids.push(id);
                    }
                });
                if (!ids.length) { continue; }
                var batch = new PB.Writer().int(1, type);
                ids.forEach(function (id) { batch.string(2, id); });
                yield sleep(randInt(state.cfg.delayMin, state.cfg.delayMax));
                if (!state.cfg.welfare.claimMail) { return; }
                var reply = yield* optionalCall(SVC.email, 'BatchClaimEmail', batch.int(3, scene));
                var pending = reply ? PB.bytesList(reply, 2).map(PB.utf8Decode) : ids;
                var retry = ids.filter(function (id) { return pending.indexOf(id) >= 0; });
                recordReward(summary, 'mailClaimed', ids.length - retry.length);
                for (var j = 0; j < retry.length; j++) {
                    yield sleep(randInt(state.cfg.delayMin, state.cfg.delayMax));
                    if (!state.cfg.welfare.claimMail) { return; }
                    var single = new PB.Writer().int(1, type).string(2, retry[j]).int(3, scene);
                    if (yield* optionalCall(SVC.email, 'ClaimEmail', single)) {
                        recordReward(summary, 'mailClaimed', 1);
                    }
                }
            }
        }
    }

    function friendEnabled() {
        return state.cfg.friend && state.cfg.friend.steal === true && !state.tripped;
    }

    function* friendFarm(summary, entered, self, gid, hostType) {
        var ids = [];
        PB.list(entered, 2).forEach(function (land) {
            var plant = PB.sub(land, 10);
            if (PB.int(land, 1) > 0 && PB.bool(plant, 16) && PB.int(plant, 18) > 0 && PB.intList(plant, 14).indexOf(self) < 0) {
                addUniqueId(ids, PB.int(land, 1));
            }
        });
        if (!ids.length || !friendEnabled()) { return; }
        var req = new PB.Writer().packedIntList(1, ids).int(2, gid).bool(3, false).int(4, hostType).int(5, 2);
        var reply = yield* optionalCall(SVC.plant, 'Harvest', req);
        if (!reply) { return; }
        if (PB.has(reply, 5)) { warn('好友农场部分地块收取受限'); }
        var rejected = PB.list(reply, 5).map(function (entry) { return PB.int(entry, 1); });
        var drops = PB.list(reply, 7).filter(function (drop) { return PB.has(drop, 2); });
        var reported = (drops.length ? drops : PB.list(reply, 1)).map(function (row) { return PB.int(row, 1); });
        if (PB.has(reply, 2) || PB.has(reply, 6) || drops.length) {
            var received = ids.filter(function (id) {
                return rejected.indexOf(id) < 0 && (!reported.length || reported.indexOf(id) >= 0);
            });
            recordReward(summary, 'friendHarvested', received.length);
        } else { warn('好友农场未获得作物'); }
    }

    function* friendRanch(summary, gid) {
        var detail = yield* optionalCall(SVC.animal, 'GetRanchDetail', new PB.Writer().int(1, gid));
        var req = new PB.Writer().int(1, gid), count = 0;
        PB.list(detail, 1).forEach(function (ranch) {
            var id = PB.int(ranch, 1);
            if (id <= 0) { return; }
            PB.list(ranch, 7).forEach(function (shelf) {
                if (PB.bool(shelf, 5) && PB.int(shelf, 3) > 0) {
                    req.message(2, new PB.Writer().int(1, id).int(2, PB.int(shelf, 1)));
                    count++;
                }
            });
        });
        if (!count || !friendEnabled()) { return; }
        var reply = yield* optionalCall(SVC.animal, 'StealProduce', req);
        if (!reply) { return; }
        var rewards = PB.list(reply, 4).filter(function (op) { return PB.has(op, 10); });
        if (!rewards.length) { warn('好友牧场未获得产物'); }
        recordReward(summary, 'friendRanchStolen', rewards.length);
    }

    function* friendSource() {
        var plat = state.oops && state.oops.plat, qq = false, rows, cached = [];
        try { qq = !!plat && plat.getPlatName() === 'qq'; } catch (e) { }
        if (plat && typeof plat.getFriendStorage === 'function') {
            var timer;
            try {
                rows = yield Promise.race([plat.getFriendStorage(), new Promise(function (resolve) {
                    timer = setTimeout(resolve, state.cfg.rpcTimeoutMs || 15000);
                })]);
            } catch (e) { warn('好友存储读取失败，尝试缓存'); }
            finally { clearTimeout(timer); }
        }
        try {
            var manager = state.friendManager && (state.friendManager.ins || state.friendManager);
            if (manager && Array.isArray(manager.clientFriendList)) { cached = manager.clientFriendList; }
        } catch (e) { }
        var seen = Object.create(null), ids = [];
        state.moduleIds.forEach(function (id) {
            var ns = state.modules[id];
            try {
                [ns.GlobalData, ns.default, ns].forEach(function (owner) {
                    var model = owner && owner.selfModel;
                    var own = model && (model.openId || model.open_id);
                    if (own) { seen[String(own).trim()] = true; }
                });
            } catch (e) { }
        });
        function collect(row) {
            var id = row && (row.openid || row.open_id || row.openId);
            if (typeof id !== 'string') { return; }
            id = id.trim();
            if (id && !seen[id]) { seen[id] = true; ids.push(id); }
        }
        if (Array.isArray(rows)) { rows.forEach(collect); }
        if (!ids.length) { cached.forEach(collect); }
        return { sync: qq || ids.length > 0, ids: ids, cached: cached };
    }

    function* sceneFriends(source, scene, ranch) {
        var request = new PB.Writer(), reply;
        if (source.sync) {
            // SyncAll is a full snapshot, not paginated. Empty lists omit repeated field 2.
            source.ids.forEach(function (id) { request.string(2, id); });
            reply = yield* optionalCall(SVC.friend, 'SyncAll', request.int(3, scene));
        } else {
            reply = yield* optionalCall(SVC.friend, 'GetAll', request.int(1, scene));
        }
        // Both replies use field 1 for repeated GameFriend.
        var friends = PB.list(reply, 1);
        if (source.sync && !source.ids.length && !friends.length && source.cached.length) {
            return source.cached.filter(function (f) {
                return f && !f.is_banned && (ranch ? f.big_farm_status && f.big_farm_status.steal_lot_count > 0 :
                    f.plant && f.plant.steal_plant_num > 0);
            }).map(function (f) { return { gid: Number(f.gid), hostType: Number(f.host_type) || 0 }; });
        }
        return friends.filter(function (f) {
            var status = PB.sub(f, ranch ? 23 : 9);
            return !PB.bool(f, 15) && (ranch ? PB.int(status, 4) > 0 || PB.bool(status, 1) : PB.int(status, 6) > 0);
        }).map(function (f) { return { gid: PB.int(f, 1), hostType: PB.int(f, 11) }; });
    }

    function* friendScene(summary, self, scene, source) {
        var ranch = scene === SCENE_BIG_FARM;
        var friends = yield* sceneFriends(source, scene, ranch), visited = [];
        for (var i = 0; i < friends.length && visited.length < 20; i++) {
            var gid = friends[i].gid, hostType = friends[i].hostType;
            if (!Number.isSafeInteger(gid) || gid <= 0 || gid === self || visited.indexOf(gid) >= 0) { continue; }
            if (!friendEnabled()) { return; }
            yield sleep(randInt(state.cfg.delayMin, state.cfg.delayMax));
            if (!friendEnabled()) { return; }
            visited.push(gid);
            var enter = new PB.Writer().int(1, gid).int(2, 2).int(3, hostType);
            var leave = new PB.Writer().int(1, gid).int(2, hostType);
            try {
                var entered = yield* optionalCall(SVC.visit, ranch ? 'EnterHomestead' : 'Enter', enter);
                if (entered && friendEnabled()) {
                    if (ranch) { yield* friendRanch(summary, gid); }
                    else { yield* friendFarm(summary, entered, self, gid, hostType); }
                }
            } finally {
                var left = yield* optionalCall(SVC.visit, ranch ? 'LeaveHomestead' : 'Leave', leave);
            }
            if (!left) { return false; }
        }
        return true;
    }

    function* friendCycle(summary) {
        var self = resolveHostGid();
        if (!Number.isSafeInteger(self) || self <= 0) { warn('尚未确认自己的 GID，跳过好友收取'); return; }
        var source = yield* friendSource();
        if (!friendEnabled()) { return; }
        var left = yield* friendScene(summary, self, SCENE_OLD_FARM, source);
        if (left && friendEnabled() && (state.latestRanches.length || state.mcboot.animal || state.mcboot.services.animalService)) {
            yield* friendScene(summary, self, SCENE_BIG_FARM, source);
        }
    }

    function* welfareCycle(summary) {
        var cfg = state.cfg.welfare;
        if (!state.tripped && cfg.mallDailyFree) { yield claimMallDailyFree(summary); }
        if (!state.tripped && cfg.dailyShare) { yield claimDailyShare(summary); }
        if (!state.tripped && cfg.mysteryShop) { yield mysteryShopCycle(summary); }
        if (!state.tripped && cfg.rareShop) {
            try { yield* rareShopCycle(summary); } catch (e) { warn('稀有商店跳过：' + e); }
        }
    }

    // ---------------------------------------------------------------------
    // 12. 原生画面同步（不参与业务错误计数和巡检调度）
    // ---------------------------------------------------------------------
    async function visualStep(fn) {
        try { return await fn(); } catch (e) { return false; }
    }

    async function syncGameVisuals(changes) {
        try {
            var cycle = state.cycleCount;
            var jobs = [];
            function current() {
                return state.cfg.autoRefreshUi !== false && state.cycleCount === cycle && !state.busy;
            }
            function farmModel() { return state.smc && state.smc.farm && state.smc.farm.FarmModel; }
            function ownRanch() {
                var helper = state.ranchDataHelper;
                return current() && helper && typeof helper.getCurrentHostGid === 'function' && helper.getCurrentHostGid() === 0;
            }
            function refresh(changed, label, fn) {
                if (!changed) { return; }
                jobs.push(visualStep(async function () { return current() && (await fn()) ? label : false; }));
            }

            refresh(changes.farmLandsChanged, '农场土地', async function () {
                var model = farmModel();
                if (model && model.isOwerFarm === false) { return false; }
                var message = state.oops && state.oops.message;
                var plantpb = state.gamepb && state.gamepb.plantpb;
                var replyType = plantpb && plantpb.AllLandsReply;
                if (!message || typeof message.dispatchEvent !== 'function' || !replyType || typeof replyType.decode !== 'function') {
                    return false;
                }
                var reply = await rpc(SVC.plant, 'AllLands', ENC.allLands(0));
                if (!reply.ok || !current()) { return false; }
                // The user may have navigated while the request was in flight.
                model = farmModel();
                if (model && model.isOwerFarm === false) { return false; }
                var decoded = replyType.decode(reply.bytes);
                if (!decoded || !Array.isArray(decoded.lands)) { return false; }
                // The scheduler needs its normalized timestamps, not native protobuf objects.
                visualStep(function () {
                    state.latestLands = DEC.allLands(reply.bytes).lands;
                    updateNextHarvest(true);
                });
                if (model && decoded.operation_limits) {
                    visualStep(function () {
                        if (typeof model.setOperationLimits === 'function') { return model.setOperationLimits(decoded.operation_limits); }
                    });
                }
                var landsUpdated = visualStep(async function () {
                    // FarmUpdateSystem compares the gid by strict equality, including Long identity.
                    var gid = model && model.player_id;
                    return (await message.dispatchEvent('LANDS_UPDATED', {
                        lands: decoded.lands,
                        hostGid: gid == null ? resolveHostGid() : gid,
                        host_type: (model && model.host_type) || 0
                    })) !== false;
                });
                var detailUpdated = visualStep(async function () {
                    return (await message.dispatchEvent('FORCE_REFRESH_PLANT_DETAIL', null)) !== false;
                });
                var updated = await Promise.all([landsUpdated, detailUpdated]);
                return updated[0] || updated[1];
            });

            refresh(changes.bagChanged, '仓库', async function () {
                var manager = state.itemManager && state.itemManager.ins;
                var itempb = state.gamepb && state.gamepb.itempb;
                var replyType = itempb && itempb.BagReply;
                if (!manager || typeof manager.updateItemInfo !== 'function' || !replyType || typeof replyType.decode !== 'function') {
                    return false;
                }
                var reply = await rpc(SVC.item, 'Bag', ENC.empty());
                if (!reply.ok || !current()) { return false; }
                var decoded = replyType.decode(reply.bytes);
                return decoded && decoded.item_bag && (await manager.updateItemInfo(decoded.item_bag)) !== false;
            });

            refresh(changes.taskChanged, '任务', async function () {
                var manager = state.taskManager && state.taskManager.ins;
                return manager && typeof manager.requestTaskData === 'function' && (await manager.requestTaskData()) !== false;
            });

            refresh(changes.ranchChanged, '牧场', async function () {
                if (!ownRanch()) { return false; }
                var poll = state.ranchPollHelper, animal = state.animalSyncHelper, data = state.ranchDataHelper;
                if (poll && typeof poll.pollNow === 'function') { return (await poll.pollNow()) !== false; }
                if (!animal || typeof animal.getRanchDetail !== 'function' || typeof data.getEpoch !== 'function') { return false; }
                var result = await animal.getRanchDetail({ hostGid: 0, requestSeq: data.getEpoch() });
                return result !== null && result !== false;
            });

            refresh(changes.feedMachineIds.length, '加草机', async function () {
                if (!ownRanch()) { return false; }
                var grass = state.grassMachineSyncHelper, updated = false;
                if (!grass || typeof grass.refreshDetail !== 'function') { return false; }
                for (var i = 0; i < changes.feedMachineIds.length; i++) {
                    if (!ownRanch()) { break; }
                    if (await visualStep(async function () { return (await grass.refreshDetail(changes.feedMachineIds[i])) !== false; })) {
                        updated = true;
                    }
                }
                return updated;
            });

            var refreshed = (await Promise.all(jobs)).filter(Boolean);
            if (refreshed.length) { log('已同步刷新游戏画面（' + refreshed.join('、') + '）'); }
        } catch (e) { /* Optional host integration must never reject. */ }
    }

    // ---------------------------------------------------------------------
    // 13. 巡检引擎
    // ---------------------------------------------------------------------
    function newSummary(reason) {
        return {
            reason: reason || 'manual',
            startedAt: ts(),
            durationMs: 0,
            lands: 0, harvested: 0, removed: 0, watered: 0, weeded: 0, insect: 0, planted: 0, sold: 0,
            farmTasks: 0, activeChests: 0, petTravelOps: 0, mallFree: 0, shareClaimed: 0, mysteryBought: 0, rareShopBought: 0, activityClaimed: 0,
            ranchRanches: 0, ranchAnimals: 0, ranchHarvested: 0, ranchProduced: 0, ranchPlaced: 0, ranchCleaned: 0, ranchFed: 0, ranchGrass: 0, ranchUpgraded: 0, ranchTasks: 0,
            mailClaimed: 0, friendHarvested: 0, friendRanchStolen: 0,
            skippedRanch: '',
            errors: 0
        };
    }

    function summaryText(sm) {
        if (!sm) { return ''; }
        var parts = [];
        if (sm.harvested) { parts.push('收菜' + sm.harvested); }
        if (sm.removed) { parts.push('铲枯' + sm.removed); }
        if (sm.watered) { parts.push('浇水' + sm.watered); }
        if (sm.weeded) { parts.push('除草' + sm.weeded); }
        if (sm.insect) { parts.push('捉虫' + sm.insect); }
        if (sm.planted) { parts.push('补种' + sm.planted); }
        if (sm.sold) { parts.push('出售' + sm.sold); }
        if (sm.farmTasks) { parts.push('农场任务' + sm.farmTasks); }
        if (sm.activeChests) { parts.push('活跃宝箱' + sm.activeChests); }
        if (sm.petTravelOps) { parts.push('宠物出游' + sm.petTravelOps); }
        if (sm.ranchHarvested) { parts.push('牧场收获' + sm.ranchHarvested); }
        if (sm.ranchProduced) { parts.push('赶生产' + sm.ranchProduced); }
        if (sm.mailClaimed) { parts.push('邮件奖励' + sm.mailClaimed); }
        if (sm.friendHarvested) { parts.push('好友作物' + sm.friendHarvested); }
        if (sm.friendRanchStolen) { parts.push('好友牧场产物' + sm.friendRanchStolen); }
        if (sm.mallFree) { parts.push('商城福利' + sm.mallFree); }
        if (sm.shareClaimed) { parts.push('每日分享' + sm.shareClaimed); }
        if (sm.rareShopBought) { parts.push('稀有商店' + sm.rareShopBought); }
        if (sm.mysteryBought) { parts.push('神秘商人' + sm.mysteryBought); }
        if (sm.activityClaimed) { parts.push('活动领奖' + sm.activityClaimed); }
        if (sm.ranchPlaced) { parts.push('补养' + sm.ranchPlaced); }
        if (sm.ranchCleaned) { parts.push('清扫' + sm.ranchCleaned); }
        if (sm.ranchFed) { parts.push('喂食' + sm.ranchFed); }
        if (sm.ranchGrass) { parts.push('添草' + sm.ranchGrass); }
        if (sm.ranchUpgraded) { parts.push('设施升级' + sm.ranchUpgraded); }
        if (sm.ranchTasks) { parts.push('牧场任务' + sm.ranchTasks); }
        if (!parts.length) { return '本轮无变更'; }
        return parts.join('，');
    }

    function estimateMatureAt(plant, table, phaseNames) {
        var row = getTableRow(table, plant.id);
        if (!row || typeof row.grow_phases !== 'string') { return 0; }
        var stages = row.grow_phases.split(';'), durations = [], byStage = Object.create(null);
        for (var i = 0; i < stages.length; i++) {
            var parts = stages[i].trim().split(':'), seconds = Number(parts[1]);
            if (!parts[0] || !isFinite(seconds) || seconds < 0) { continue; }
            byStage[parts[0].trim()] = durations.length;
            durations.push(seconds);
        }
        // Anchor to the latest timestamped growth phase that matches the table.
        var anchorAt = 0, anchorIndex;
        var phases = plant.phases || [];
        for (var j = 0; j < phases.length; j++) {
            var phase = phases[j], beginMs = toEpochMs(phase.beginTime);
            if (!(phase.phase >= 1 && phase.phase < PHASE_MATURE) || beginMs <= anchorAt) { continue; }
            var index = byStage[phaseNames[phase.phaseId]];
            if (index === undefined) { index = byStage[phase.phaseId || phase.phase]; }
            if (index === undefined && phase.phase === 1) { index = 0; }
            if (index !== undefined) {
                anchorAt = beginMs;
                anchorIndex = index;
            }
        }
        if (!anchorAt) { return 0; }
        for (var k = anchorIndex; k < durations.length; k++) { anchorAt += durations[k] * 1000; }
        return anchorAt;
    }

    function computeNextHarvest(lands, ranches, nowMs) {
        var farmNextAt = 0, ranchNextAt = 0, ranchReason = '';
        var table, phaseNames;
        (lands || []).forEach(function (land) {
            var plant = land && land.unlocked && land.plant;
            if (!plant || !(plant.phase >= 1 && plant.phase < PHASE_MATURE)) { return; }
            var at = plant.matureAtMs || 0;
            if (!at && plant.phases && plant.phases.some(function (p) { return p.beginTime > 0; })) {
                try {
                    if (table === undefined) { table = getTable('Plant') || null; }
                    if (!phaseNames) {
                        phaseNames = {};
                        for (var i = 0; i < state.moduleIds.length; i++) {
                            var names = state.modules[state.moduleIds[i]].confPhaseTypeStr;
                            if (names) { phaseNames = names; break; }
                        }
                    }
                    at = estimateMatureAt(plant, table, phaseNames);
                } catch (e) { /* 游戏配置表可能尚未就绪 */ }
            }
            if (at > nowMs && (!farmNextAt || at < farmNextAt)) { farmNextAt = at; }
        });
        function considerRanch(at, reason) {
            if (at > nowMs && (!ranchNextAt || at < ranchNextAt)) {
                ranchNextAt = at;
                ranchReason = reason;
            }
        }
        (ranches || []).forEach(function (ranch) {
            (ranch.animals || []).forEach(function (animal) {
                considerRanch(animal.produceReadyAtMs, '牧场动物产出');
                considerRanch(animal.deliveringUntilMs, '牧场交付完成');
                considerRanch(animal.matureReadyAtMs, '牧场动物成熟');
            });
        });
        var farmFirst = farmNextAt && (!ranchNextAt || farmNextAt <= ranchNextAt);
        return {
            nextHarvestAt: farmFirst ? farmNextAt : ranchNextAt,
            nextHarvestReason: farmFirst ? '农场作物成熟' : ranchReason,
            farmNextAt: farmNextAt,
            ranchNextAt: ranchNextAt
        };
    }

    function updateNextHarvest(onlyIfChanged) {
        var now = ts();
        var due = computeNextHarvest(state.latestLands, state.latestRanches, now);
        if (onlyIfChanged && due.nextHarvestAt === state.nextHarvestAt && due.nextHarvestReason === state.nextHarvestReason &&
            due.farmNextAt === state.farmNextAt && due.ranchNextAt === state.ranchNextAt) { return; }
        state.harvestScheduleKnown = true;
        state.nextHarvestAt = due.nextHarvestAt;
        state.nextHarvestReason = due.nextHarvestReason;
        state.farmNextAt = due.farmNextAt;
        state.ranchNextAt = due.ranchNextAt;
        if (due.nextHarvestAt > now) {
            log('下次可收获：' + formatClock(due.nextHarvestAt) + '（约 ' +
                formatRemain(due.nextHarvestAt - now) + '后 · ' + due.nextHarvestReason + '）');
        }
        if (state.running && !state.tripped) { scheduleNext(); }
        else { emitStatus(); }
    }

    // Accept already decoded, read-only scene snapshots. Never initiate network traffic here.
    function reportActivitySnapshot(scenes, bridge) {
        if (state.cfg.activityMonitor !== true || !Array.isArray(scenes)) { return; }
        var seen = Object.create(null), suppressed = Object.create(null), entries = [], now = Date.now();
        function millis(t) { return t < 1e12 ? t * 1000 : t; }
        function active(item, summary) {
            return item && (summary || item.status === 1 || item.status === 3) &&
                (!item.startTime || millis(item.startTime) <= now) && (!item.endTime || millis(item.endTime) > now);
        }
        function add(head, scene, groupId, child) {
            if (!head) { return; }
            var id = String(head.id);
            if (!/^[1-9]\d{0,18}$/.test(id) || seen[id] || entries.length >= 100) { return; }
            var headType = Number(head.type || 0);
            if (headType === 1 || headType === 5) {
                seen[id] = true;
                return;
            }
            seen[id] = true;
            var bodyTag = Number(child && child.bodyTag || 0);
            var supported = child
                ? (child.supported === true || (bodyTag > 0 ? SUPPORTED_ACTIVITY_BODY_TAGS.indexOf(bodyTag) >= 0 : SUPPORTED_ACTIVITY_TYPES.indexOf(headType) >= 0))
                : (SUPPORTED_ACTIVITY_TYPES.indexOf(headType) >= 0);
            var noAuto = !supported && (child
                ? (child.noAuto === true || (bodyTag > 0 ? NO_AUTO_ACTIVITY_BODY_TAGS.indexOf(bodyTag) >= 0 : NO_AUTO_ACTIVITY_TYPES.indexOf(headType) >= 0))
                : (NO_AUTO_ACTIVITY_TYPES.indexOf(headType) >= 0));
            entries.push({ id: id, scene: scene, groupId: String(head.groupId || groupId || 0),
                name: String(head.name || id).slice(0, 80), type: headType,
                bodyTag: bodyTag, bodyName: String((child && child.bodyName) || ACTIVITY_BODY_NAMES[bodyTag] || '').slice(0, 48),
                supported: supported, noAuto: noAuto, startTime: Number(head.startTime || 0),
                endTime: Number(head.endTime || 0), status: Number(head.status || 0) });
        }
        var valid = scenes.filter(function (s) { return s && (s.scene === 1 || s.scene === 2 || s.scene === 3); });
        if (!valid.length) { return; }
        valid.forEach(function (s) {
            (s.groups || []).forEach(function (group) {
                if (!group || !group.head) { return; }
                var children = group.children || [];
                if (!active(group.head)) {
                    suppressed[String(group.head.id)] = true;
                    children.forEach(function (child) {
                        if (child && child.head) { suppressed[String(child.head.id)] = true; }
                    });
                    return;
                }
                children.forEach(function (child) {
                    if (!child || !child.head) { return; }
                    if (active(child.head)) { add(child.head, s.scene, group.head.id, child); }
                    else { suppressed[String(child.head.id)] = true; }
                });
                var headType = Number(group.head.type || 0);
                if (headType === 1 || headType === 5 || children.length > 0) {
                    suppressed[String(group.head.id)] = true;
                } else {
                    add(group.head, s.scene);
                }
            });
        });
        valid.forEach(function (s) {
            (s.allActivities || []).forEach(function (item) {
                if (active(item, true) && !suppressed[String(item.id)]) { add(item, s.scene); }
            });
        });
        var json = JSON.stringify(entries);
        if (bridge && typeof bridge.reportActivities === 'function') { bridge.reportActivities(json); }
        else { emit({ type: 'activity_report', activities_json: json }); }
    }

    function runOnce(reason) {
        if (state.busy) {
            warn('上一轮巡检尚未结束，忽略本次触发');
            return Promise.resolve({ skipped: true, reason: reason });
        }
        var automated = reason === 'auto' || reason === 'alarm' || reason === 'resume_due';
        if (!automated) { noteOk(); }
        else if (state.tripped) { return Promise.resolve({ skipped: true, reason: reason }); }

        var cfg = state.cfg, nc = getNetControl();
        if (!nc || !netReady()) {
            if (!nc) {
                warn('尚未捕获游戏网络通道（游戏可能还没登录完成），本轮跳过。诊断：System ' + (state.systemWrapped ? '已捕获' : '未捕获'));
            } else { warn('游戏网络尚未就绪（登录未完成或连接断开），本轮跳过'); }
            if (automated) {
                state.pendingDueAt = ts();
                log('定时巡检暂缓，游戏网络恢复后将自动补跑');
            }
            // A skipped run cannot replace a previously observed harvest schedule.
            if (state.running && !state.tripped) { scheduleNext(); }
            else { emitStatus(); }
            return Promise.resolve({ skipped: nc ? '网络未就绪' : true, reason: reason });
        }
        state.busy = true;
        state.pendingDueAt = 0;
        clearNextRun();
        var inspectFarm = cfg.farm.harvest || cfg.farm.removeDead || cfg.farm.care || cfg.farm.plant || cfg.farm.sell;
        var inspectRanch = cfg.ranch.enabled && (cfg.ranch.harvest || cfg.ranch.place !== false || cfg.ranch.feed || cfg.ranch.cleanStroke || cfg.ranch.upgrade);
        var preserveHome = friendEnabled() && !inspectFarm && !inspectRanch;
        if (!preserveHome) {
            state.latestLands = [];
            state.latestRanches = [];
        }
        var changes = state.roundChanges = newRoundChanges();
        var summary = newSummary(reason);
        emitStatus();
        log('开始巡检（' + (reason === 'resume_due' ? '恢复补跑' : automated ? '定时' : '手动') + '）');
        return co(function* () {
            var sharedSet = Object.create(null);
            if (inspectFarm) {
                yield farmCycle(summary);
            }
            if (!state.tripped && cfg.farm.dailyTask) {
                summary.farmTasks += yield claimTasks(SCENE_OLD_FARM, TASK_TYPE_FARM_DAILY, '农场每日', summary, sharedSet);
                if (!state.tripped) { yield claimActiveChests(SCENE_OLD_FARM, '农场', summary, false); }
            }
            if (!state.tripped && cfg.farm.petTravel) {
                try { yield* petTravelCycle(summary); } catch (e) { warn('宠物出游跳过：' + e); }
            }
            if (!state.tripped && inspectRanch) {
                resolveHostGid();
                yield ranchCycle(summary);
            }
            if (!state.tripped && cfg.ranch.enabled && cfg.ranch.dailyTask) {
                summary.ranchTasks += yield claimTasks(SCENE_BIG_FARM, RANCH_TASK_TYPES, '牧场', summary, sharedSet);
                if (!state.tripped) { yield claimActiveChests(SCENE_BIG_FARM, '牧场', summary, true); }
            }
            if (!state.tripped && (cfg.welfare.mallDailyFree || cfg.welfare.dailyShare || cfg.welfare.mysteryShop || cfg.welfare.rareShop)) {
                yield welfareCycle(summary);
            }
            if (!state.tripped && (state.cfg.welfare.autoActivity || state.cfg.activityMonitor)) {
                try { yield* activityCycle(summary, sharedSet); } catch (e) { warn('活动领取跳过：' + e); }
            }
            if (!state.tripped && state.cfg.welfare.claimMail) {
                try { yield* mailCycle(summary); } catch (e) { warn('邮件领取跳过：' + e); }
            }
            if (friendEnabled()) {
                try { yield* friendCycle(summary); } catch (e) { warn('好友收取跳过：' + e); }
            }
            return summary;
        }).then(function (result) {
            state.roundChanges = null;
            state.busy = false;
            state.cycleCount++;
            state.lastRunAt = ts();
            var sm = (result && !result.failed) ? result : summary;
            if (result && result.failed) {
                errorLog('巡检异常终止：' + (result.error && result.error.message ? result.error.message : result.error));
                summary.errors++;
            }
            sm.durationMs = ts() - sm.startedAt;
            state.lastSummary = summaryText(sm) + '（' + Math.round(sm.durationMs / 1000) + 's）';
            log('本轮结束：' + state.lastSummary);
            emit({ type: 'summary', summary: sm, text: state.lastSummary, ts: ts() });
            if (!preserveHome) { updateNextHarvest(); }
            else if (state.running && !state.tripped) { scheduleNext(); }
            else { emitStatus(); }
            if (state.cfg.autoRefreshUi !== false && (changes.farmLandsChanged || changes.bagChanged ||
                changes.taskChanged || changes.ranchChanged || changes.feedMachineIds.length)) {
                // Visual refresh is best-effort: never keep the automation cycle busy waiting for it.
                syncGameVisuals(changes);
            }
            return sm;
        });
    }

    function startLoop(silent) {
        if (state.running) { return true; }
        autoStarted = true;
        state.running = true;
        state.pendingDueAt = 0;
        noteOk();
        if (!silent) {
            log('已开启自动巡检（' + (state.cfg.smartSchedule ? '按成熟时间优先，' : '') +
                '定期间隔 ' + state.cfg.intervalMin + ' 分钟）');
        }
        scheduleNext(1500);
        return true;
    }

    function stopLoop(reason) {
        if (!state.running && state.runTimer === null && !state.pendingDueAt) { return true; }
        state.running = false;
        state.pendingDueAt = 0;
        clearNextRun();
        log('已暂停自动巡检' + (reason ? '（' + reason + '）' : ''));
        emitStatus();
        return true;
    }

    function clearNextRun() {
        if (state.runTimer !== null) { try { clearTimeout(state.runTimer); } catch (e) { } state.runTimer = null; }
        state.nextRunAt = 0;
        state.nextRunReason = '';
    }

    function scheduleNext(minDelay) {
        clearNextRun();
        if (!state.running || state.busy || state.tripped || state.pendingDueAt) { emitStatus(); return; }
        var cfg = state.cfg, now = ts(), wait;
        if (typeof minDelay === 'number') {
            wait = minDelay;
            state.nextRunReason = '即将开始';
        } else if (cfg.smartSchedule && state.nextHarvestAt > now) {
            wait = Math.max(15000, state.nextHarvestAt - now + 8000 + randInt(0, 4000));
            state.nextRunReason = state.nextHarvestReason || '到期收获';
        } else {
            var base = Math.max(3, Number(cfg.intervalMin) || 10) * 60000;
            var jitterPct = Math.max(0, Math.min(50, Number(cfg.jitterPct) || 0));
            var factor = 1 + (Math.random() * 2 - 1) * (jitterPct / 100);
            wait = Math.max(60000, Math.round(base * factor));
            state.nextRunReason = '定期巡检';
        }
        var target = state.nextRunAt = now + wait;
        function armTimer(delay) {
            try {
                state.runTimer = setTimeout(function () {
                    if (!state.running || state.nextRunAt !== target) { return; }
                    state.runTimer = null;
                    var remaining = target - ts();
                    if (remaining > 0) { armTimer(remaining); }
                    else { runOnce('auto'); }
                }, Math.min(2147483647, delay));
            } catch (e) { }
        }
        armTimer(wait);
        emitStatus();
    }

    function updateConfig(patch) {
        try {
            if (patch && typeof patch === 'string') { patch = JSON.parse(patch); }
        } catch (e) { warn('配置解析失败，已忽略'); return getDiagnostics(); }
        if (!patch || typeof patch !== 'object') { return getDiagnostics(); }
        var previous = state.cfg;
        state.cfg = mergeCfg(previous, patch);
        state.cfg.smartSchedule = !!state.cfg.smartSchedule;
        state.cfg.notifyOnHarvest = !!state.cfg.notifyOnHarvest;
        state.cfg.farm.petTravel = !!state.cfg.farm.petTravel;
        state.cfg.ranch.upgrade = !!state.cfg.ranch.upgrade;
        state.cfg.delayMin = Math.max(0, Number(state.cfg.delayMin) || 0);
        state.cfg.delayMax = Math.max(state.cfg.delayMin, Number(state.cfg.delayMax) || state.cfg.delayMin);
        state.cfg.errorThreshold = Math.max(1, Number(state.cfg.errorThreshold) || 5);
        state.cfg.intervalMin = Math.max(3, Math.min(60, Number(state.cfg.intervalMin) || 10));
        log('配置已更新：巡检' + (state.cfg.enabled ? '开' : '关') + '，间隔 ' + state.cfg.intervalMin + ' 分钟，策略 ' + state.cfg.plantStrategy);
        if (state.cfg.enabled && !state.running) { startLoop(true); }
        else if (!state.cfg.enabled && state.running) { stopLoop('配置关闭'); }
        else if (state.running && !state.busy && !state.pendingDueAt &&
            (previous.smartSchedule !== state.cfg.smartSchedule || previous.intervalMin !== state.cfg.intervalMin ||
                previous.jitterPct !== state.cfg.jitterPct)) { scheduleNext(); }
        else { emitStatus(); }
        return getDiagnostics();
    }

    function getDiagnostics(includeLogs) {
        var mc = state.mcboot;
        var nc = getNetControl();
        var ch = getNetChannel(nc);
        var diag = {
            version: BOT_VERSION,
            ts: ts(),
            booted: state.booted,
            bridgeChannel: state.lastBridgeChannel,
            hasQQJSCore: !!(G.QQJSCore || (G.window && G.window.QQJSCore)),
            hasWeixinJSCore: !!G.WeixinJSCore,
            hasTritonLog: !!getTritonLogScript(),
            hasSystemGlobal: !!G.System,
            systemCaptured: state.systemWrapped,
            moduleCount: state.moduleIds.length,
            sampleModules: state.moduleIds.slice(0, 10),
            netControl: !!nc,
            netControlSource: state.netControlSource,
            netReady: netReady(),
            channelState: ch && typeof ch._state === 'number' ? ch._state : -1,
            socketReadyState: ch && ch._socket && typeof ch._socket.readyState === 'number' ? ch._socket.readyState : -1,
            clientSeq: ch && typeof ch.clientSeq === 'number' ? ch.clientSeq : -1,
            pb: {
                mygamepb: !!state.mygamepb,
                gamepb: !!state.gamepb,
                gatepb: !!state.gatepb,
                animalpbModule: !!state.modules['chunks:///_virtual/animalpb.ts'],
                codec: 'internal'
            },
            methodNames: !!state.methodNames,
            mcboot: {
                animal: mc.animal,
                homestead: mc.homestead,
                index: mc.index,
                services: Object.keys(mc.services || {})
            },
            wxSocket: state.wxSocket,
            wssHost: state.wssHost,
            hostGid: resolveHostGid(),
            ranchInstIds: state.ranchInstIds.slice(0, 8),
            running: !!state.running,
            busy: !!state.busy,
            cycleCount: state.cycleCount,
            consecutiveErrors: state.consecutiveErrors,
            tripped: state.tripped,
            lastRunAt: state.lastRunAt,
            nextRunAt: state.nextRunAt,
            nextRunReason: state.nextRunReason,
            nextHarvestAt: state.nextHarvestAt,
            nextHarvestReason: state.nextHarvestReason,
            harvestScheduleKnown: state.harvestScheduleKnown,
            farmNextAt: state.farmNextAt,
            ranchNextAt: state.ranchNextAt,
            smartSchedule: !!state.cfg.smartSchedule,
            lastSummary: state.lastSummary,
            config: state.cfg,
            logs: (includeLogs === false) ? [] : logs.slice(-50)
        };
        state.lastDiag = diag;
        return diag;
    }

    /** 立即向 Java 侧推送一次完整诊断（悬浮面板「刷新诊断」按钮使用） */
    function pushDiag() {
        try { emit({ type: 'diag', diag: getDiagnostics(true), ts: ts() }); } catch (e) { }
        try { emitStatus(); } catch (e) { }
        return true;
    }

    // ---------------------------------------------------------------------
    // 14. 对外 API（Java 通过 evaluateJs 调用）
    // ---------------------------------------------------------------------
    var api = {
        __installed____: true,
        version: BOT_VERSION,
        getDiagnostics: getDiagnostics,
        updateConfig: updateConfig,
        reportActivitySnapshot: reportActivitySnapshot,
        setHeadlessMute: setHeadlessMute,
        runOnce: function (reason) { return runOnce(reason || 'manual'); },
        startLoop: function () { return startLoop(false); },
        stopLoop: function () { return stopLoop('手动'); },
        ping: function () { return { ok: true, version: BOT_VERSION, ts: ts() }; },
        pushDiag: pushDiag,
        __internals: {
            PB: PB,
            ENC: ENC,
            DEC: DEC,
            state: state,
            rpc: rpc,
            getNetControl: getNetControl,
            computeNextHarvest: computeNextHarvest,
            syncGameVisuals: syncGameVisuals,
            formatRemain: formatRemain,
            formatClock: formatClock,
            DEFAULT_CFG: DEFAULT_CFG
        }
    };
    G.__qqFarmAuto = api;

    // ---------------------------------------------------------------------
    // 15. 启动
    // ---------------------------------------------------------------------
    state.booted = true;
    state.bootedAt = ts();
    installSystemHook();
    hookWxSocket();
    hookAudioApis();

    var autoStarted = false;
    var heartbeatTick = 0;
    function heartbeat() {
        hookAudioApis();
        if (!state.wxSocket) { hookWxSocket(); }
        try {
            if (!state.netControl) { getNetControl(); }
            if (state.cfg && state.cfg.enabled && !autoStarted && !state.tripped && getNetControl()) {
                startLoop(false);
            }
            if (state.running && !state.busy && !state.tripped) {
                if (state.pendingDueAt > 0 && netReady()) {
                    state.pendingDueAt = 0;
                    runOnce('resume_due');
                } else if (state.nextRunAt > 0 && ts() >= state.nextRunAt + 2000 && netReady()) {
                    runOnce('auto');
                }
            }
        } catch (e) { }
        try { emitStatus(); } catch (e) { }
        heartbeatTick++;
        if (heartbeatTick % 2 === 0) {
            try { emit({ type: 'diag', diag: getDiagnostics(false), ts: ts() }); } catch (e) { }
        }
    }
    try { setInterval(heartbeat, 5000); } catch (e) { }
    try { setTimeout(heartbeat, 800); } catch (e) { }

    pushLog('info', '引擎已注入 v' + BOT_VERSION + '，等待捕获 System / NetControl …');
    emit({ type: 'boot', version: BOT_VERSION, ts: ts() });
    try { heartbeat(); } catch (e) { }
})();

