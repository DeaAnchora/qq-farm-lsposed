'use strict';
/**
 * qqfarm_bot.js 离线单元测试
 *
 * 思路：
 *  - 用 vm 沙箱模拟小程序 JS 全局环境（System.register / wx.connectSocket / console）；
 *  - 用一个**独立实现**的极简 protobuf 编解码器构造服务端回包、解析客户端请求，
 *    与被测脚本内部的编解码器互相印证（避免自证）；
 *  - 模拟 NetControl.sendMsg 的完整链路（gatepb.Message{meta, body}）；
 *  - 断言：请求字段、service/method 名称、动作顺序、任务筛选、牧场分支、熔断、诊断。
 */

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const BOT_PATH = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'qqfarm_bot.js');
const BOT_SRC = fs.readFileSync(BOT_PATH, 'utf8');

// ---------------------------------------------------------------------------
// A. 独立 protobuf 实现（测试侧）
// ---------------------------------------------------------------------------
class W {
    constructor() { this.b = []; }
    varint(v) {
        v = Number(v) || 0;
        if (v < 0) throw new Error('negative varint not supported in test writer');
        while (v > 127) { this.b.push((v & 0x7f) | 0x80); v = Math.floor(v / 128); }
        this.b.push(v);
        return this;
    }
    tag(f, wire) { return this.varint(f * 8 + wire); }
    int(f, v) { if (!v) return this; this.tag(f, 0); this.varint(v); return this; }
    bool(f, v) { if (!v) return this; this.tag(f, 0); this.varint(1); return this; }
    str(f, v) {
        if (!v) return this;
        const bytes = Buffer.from(String(v), 'utf8');
        this.tag(f, 2); this.varint(bytes.length);
        for (const x of bytes) this.b.push(x);
        return this;
    }
    bytes(f, arr) { if (!arr || !arr.length) return this; this.tag(f, 2); this.varint(arr.length); for (const x of arr) this.b.push(x); return this; }
    msg(f, sub) {
        const arr = (sub && typeof sub.finish === 'function') ? sub.finish() : sub;
        return this.bytes(f, arr);
    }
    intList(f, arr) { if (arr) for (const v of arr) this.int(f, v); return this; }
    finish() { return Uint8Array.from(this.b); }
}

function toU8(buf) {
    if (!buf) return new Uint8Array(0);
    if (buf instanceof Uint8Array) return buf;
    if (buf instanceof ArrayBuffer) return new Uint8Array(buf);
    if (Array.isArray(buf)) return Uint8Array.from(buf);
    if (typeof buf === 'string') return Uint8Array.from(Buffer.from(buf, 'base64'));
    if (buf.buffer) return new Uint8Array(buf.buffer, buf.byteOffset || 0, buf.byteLength || 0);
    return new Uint8Array(0);
}

function parse(buf) {
    buf = toU8(buf);
    let p = 0;
    const out = {};
    function rv() {
        let shift = 0, res = 0;
        while (p < buf.length) {
            const b = buf[p++];
            res += (b & 0x7f) * Math.pow(2, shift);
            if (!(b & 0x80)) return res;
            shift += 7;
        }
        return res;
    }
    while (p < buf.length) {
        const key = rv();
        if (!key) break;
        const f = Math.floor(key / 8), wire = key & 7;
        let v;
        if (wire === 0) v = rv();
        else if (wire === 2) { const len = rv(); v = buf.slice(p, p + len); p += len; }
        else if (wire === 5) { v = buf.slice(p, p + 4); p += 4; }
        else if (wire === 1) { v = buf.slice(p, p + 8); p += 8; }
        else break;
        (out[f] || (out[f] = [])).push({ w: wire, v });
    }
    return out;
}

const PBQ = {
    num(m, f, def) {
        const l = (m && m[f]) || [];
        for (let i = l.length - 1; i >= 0; i--) if (l[i].w === 0) return l[i].v;
        return def === undefined ? 0 : def;
    },
    bool(m, f) { return PBQ.num(m, f, 0) !== 0; },
    str(m, f) {
        const l = (m && m[f]) || [];
        for (let i = l.length - 1; i >= 0; i--) if (l[i].w === 2) return Buffer.from(l[i].v).toString('utf8');
        return '';
    },
    subs(m, f) {
        return ((m && m[f]) || []).filter((e) => e.w === 2).map((e) => parse(e.v));
    },
    sub(m, f) {
        const s = PBQ.subs(m, f);
        return s.length ? s[s.length - 1] : null;
    },
    ints(m, f) {
        const out = [];
        for (const e of ((m && m[f]) || [])) {
            if (e.w === 0) out.push(e.v);
            else if (e.w === 2) {
                let p = 0;
                const b = e.v;
                while (p < b.length) {
                    let shift = 0, res = 0;
                    while (p < b.length) { const x = b[p++]; res += (x & 0x7f) * Math.pow(2, shift); if (!(x & 0x80)) break; shift += 7; }
                    out.push(res);
                }
            }
        }
        return out;
    }
};

// ---------------------------------------------------------------------------
// B. 模拟服务端
// ---------------------------------------------------------------------------
function buildItem(id, count) { return new W().int(1, id).int(2, count).finish(); }

function buildPlant(phase, dryNum, weedOwners, insectOwners) {
    const w = new W();
    w.int(1, 5001);                       // plant.id
    w.msg(4, new W().int(1, phase));      // phases[0].phase = 当前阶段
    w.int(6, dryNum || 0);                // dry_num
    w.intList(12, weedOwners || []);      // weed_owners
    w.intList(13, insectOwners || []);    // insect_owners
    w.int(11, 3);                         // fruit_num
    return w.finish();
}

function buildLand(id, unlocked, plantBytes, level) {
    const w = new W().int(1, id).bool(2, unlocked).int(3, level);
    if (plantBytes) w.bytes(10, plantBytes);
    return w.finish();
}

function buildTask(id, type, progress, total, claimed, unlocked) {
    return new W().int(1, id).int(2, progress).bool(3, claimed).bool(4, unlocked)
        .int(6, total).int(10, type).finish();
}

function buildActive(type, progress, rewards) {
    const w = new W().int(1, type).int(2, progress);
    for (const r of rewards) w.msg(3, new W().int(1, r.pointId).int(2, r.need).int(3, r.status));
    return w.finish();
}

function buildAnimal(ranchInst, slot, animalInst, animalId, stage, opts) {
    const o = opts || {};
    return new W().int(1, ranchInst).int(2, slot).int(3, animalInst).int(4, animalId)
        .int(5, stage).int(6, o.produce || 0)
        .bool(7, !!o.canHarvest).int(10, o.growReadyAtMs).int(11, o.produceReadyAtMs)
        .bool(12, !!o.grassBlocked).int(14, o.infantReadyAtMs).bool(15, !!o.producing)
        .bool(16, !!o.canDeliver).int(17, o.deliveringUntilMs).bool(18, !!o.canFeed)
        .int(25, o.matureReadyAtMs)
        .msg(30, new W().bool(8, o.strokable).intList(9, o.strokedGids)).finish();
}

const EMPTY = new Uint8Array(0);
// Synthetic game IDs; not tied to any QQ account.
const HOST_GID = 1 << 24;
const OTHER_GID = HOST_GID + 1;

function makeServer() {
    const calls = [];
    const stats = {
        allLands: 0, harvest: 0, removePlant: 0, water: 0, weed: 0, insect: 0, plant: 0, sell: 0,
        taskInfo: 0, batchClaim: 0, claimTask: 0, claimDaily: 0,
        ranchDetail: 0, harvestRanch: 0, cleanAll: 0, stroke: 0, feedAnimal: 0,
        buildingList: 0, facilityDetail: 0, addFeed: 0, bag: 0, shopProfiles: 0, shopInfo: 0
    };

    function reply(body) { return { code: 0, body: body }; }

    function handle(payload, method, service) {
        const m = parse(payload);
        calls.push({ method, service, m });

        switch (method) {
            case 'AllLands': {
                stats.allLands++;
                const w = new W();
                w.msg(1, buildLand(1, true, buildPlant(6, 0, [], [])));          // 成熟 -> 收
                w.msg(1, buildLand(2, true, buildPlant(7, 0, [], [])));          // 枯萎 -> 铲
                w.msg(1, buildLand(3, true, buildPlant(3, 1, [888], [888])));    // 缺水/草/虫 -> 照料
                w.msg(1, buildLand(4, true, null));                              // 空地 -> 补种
                w.msg(1, buildLand(5, true, null));                              // 空地 -> 补种
                w.msg(1, buildLand(6, false, null));                             // 未解锁 -> 跳过
                return reply(w.finish());
            }
            case 'Harvest': {
                stats.harvest++;
                return reply(new W().msg(2, buildItem(1001, 5)).finish());
            }
            case 'RemovePlant': stats.removePlant++; return reply(EMPTY);
            case 'WaterLand': stats.water++; return reply(EMPTY);
            case 'WeedOut': stats.weed++; return reply(EMPTY);
            case 'Insecticide': stats.insect++; return reply(EMPTY);
            case 'Plant': stats.plant++; return reply(EMPTY);
            case 'Sell': stats.sell++; return reply(new W().msg(1, buildItem(1001, 5)).msg(2, buildItem(99, 450)).finish());
            case 'Bag': {
                stats.bag++;
                const items = new W().msg(1, buildItem(20101, 9)).msg(1, buildItem(20102, 1)).finish();
                return reply(new W().msg(1, items).finish());
            }
            case 'GetBag':
            case 'GetMallListBySlotType':
            case 'CheckCanShare':
            case 'GetActiveNPC':
            case 'GetTravelInfo':
            case 'GetDogInfo':
            case 'GetCardBook':
            case 'List': return reply(EMPTY);
            case 'ShopProfiles': {
                stats.shopProfiles++;
                return reply(new W().msg(1, new W().int(1, 55).int(3, 2).str(2, '种子商店')).finish());
            }
            case 'ShopInfo': {
                stats.shopInfo++;
                const w = new W();
                w.msg(1, new W().int(1, 501).int(3, 100).bool(5, true).int(6, 20101).int(7, 1));
                w.msg(1, new W().int(1, 502).int(3, 50).bool(5, true).int(6, 20102).int(7, 1));
                return reply(w.finish());
            }
            case 'BuyGoods': return reply(new W().msg(2, buildItem(20101, 2)).finish());
            case 'TaskInfo': {
                stats.taskInfo++;
                const scene = PBQ.num(m, 1, 0);
                const ti = new W();
                if (scene === 2) {
                    ti.msg(1, buildTask(21, 5, 3, 3, false, true));
                    ti.msg(1, buildTask(22, 9, 1, 3, false, true));
                } else {
                    ti.msg(1, buildTask(11, 2, 5, 5, false, true));
                    ti.msg(1, buildTask(12, 2, 1, 5, false, true));
                    ti.msg(1, buildTask(13, 2, 5, 5, true, true));   // 已领
                    ti.msg(1, buildTask(14, 3, 5, 5, false, true));  // 其它 task_type
                    ti.msg(4, buildActive(1, 60, [
                        { pointId: 1, need: 50, status: 1 },
                        { pointId: 2, need: 100, status: 1 },
                        { pointId: 3, need: 10, status: 2 }
                    ]));
                    ti.msg(4, buildActive(2, 100, [{ pointId: 9, need: 1, status: 1 }]));
                }
                return reply(new W().msg(1, ti.finish()).finish());
            }
            case 'BatchClaimTaskReward': stats.batchClaim++; return reply(EMPTY);
            case 'ClaimTaskReward': stats.claimTask++; return reply(EMPTY);
            case 'ClaimDailyReward': stats.claimDaily++; return reply(EMPTY);
            case 'GetRanchDetail': {
                stats.ranchDetail++;
                const ranch = new W()
                    .int(1, 9001).int(2, 12).int(3, 4)
                    .msg(4, buildAnimal(9001, 0, 7001, 101, 5, { canHarvest: true, produce: 2 }))
                    .msg(4, buildAnimal(9001, 1, 7002, 102, 4, { canFeed: true, grassBlocked: true }))
                    .msg(4, buildAnimal(9001, 2, 7003, 101, 5, { strokable: true, strokedGids: [HOST_GID] }))
                    .msg(4, buildAnimal(9001, 3, 7004, 101, 3, { strokable: true, strokedGids: [OTHER_GID] }))
                    .msg(5, new W().int(1, 0).int(2, Date.now() - 5000))
                    .msg(7, new W().int(1, 0).int(3, 3).bool(4, true))
                    .msg(8, new W().int(1, 3).int(2, 888).int(3, 1));
                return reply(new W().msg(1, ranch).int(2, 300).finish());
            }
            case 'HarvestRanch': stats.harvestRanch++; return reply(new W().msg(1, EMPTY).finish());
            case 'CleanAllRanch': stats.cleanAll++; return reply(new W().msg(1, EMPTY).finish());
            case 'StrokeAnimal': {
                stats.stroke++;
                return reply(new W().bool(3, true).int(4, 5).finish());
            }
            case 'FeedAnimal': stats.feedAnimal++; return reply(new W().msg(1, EMPTY).finish());
            case 'GetBuildingList': {
                stats.buildingList++;
                const w = new W();
                w.msg(1, new W().int(1, 8101).int(2, 3).int(3, 1));
                w.msg(1, new W().int(1, 8102).int(2, 9).int(3, 1));
                return reply(w.finish());
            }
            case 'GetFacilityDetail': {
                stats.facilityDetail++;
                const inst = PBQ.num(m, 1, 0);
                if (inst === 8101) {
                    const fm = new W().int(1, 0).int(2, 5).int(4, 0).bool(7, true).int(8, 1).finish();
                    return reply(new W().msg(1, new W().int(1, 8101).msg(21, fm)).finish());
                }
                return reply(new W().msg(1, new W().int(1, inst)).finish());
            }
            case 'AddFeed': stats.addFeed++; return reply(new W().msg(1, new W().int(1, 10).int(8, 0)).finish());
            default:
                return { code: 404, body: EMPTY, message: 'unknown method ' + method };
        }
    }

    return { calls, stats, handle };
}

// ---------------------------------------------------------------------------
// C. 沙箱
// ---------------------------------------------------------------------------
function createSystem() {
    const registry = new Map();
    const system = {
        register(id, deps, declare) {
            registry.set(id, { deps, declare });
            return system;
        },
        get(id) { return registry.get(id); },
        entries: registry
    };
    return { system, registry };
}

function loadBot(sandboxExtra) {
    const logs = [];
    const timers = [];
    const sandbox = Object.assign({
        console: { log: (...a) => logs.push(a.map(String).join(' ')) },
        setTimeout: (fn, ms) => { const id = setTimeout(fn, Math.min(Number(ms) || 0, 2)); return id; },
        clearTimeout: (id) => clearTimeout(id),
        setInterval: () => 0,
        clearInterval: () => { }
    }, sandboxExtra || {});
    vm.createContext(sandbox);
    vm.runInContext(BOT_SRC, sandbox, { filename: 'qqfarm_bot.js' });
    return { sandbox, logs, api: sandbox.__qqFarmAuto };
}

/** 注册并执行一个模块（模拟 SystemJS 的 declare/execute 阶段） */
function defineAndRun(sys, id, impl) {
    sys.system.register(id, [], (exportFn) => {
        return {
            setters: [],
            execute: () => impl(exportFn)
        };
    });
    const rec = sys.system.get(id);
    const res = rec.declare(() => { });
    res.execute();
}

/**
 * 构造完整环境：System + NetControl + gamepb + mcboot 模块
 */
function bootFarm(server, sandboxExtra) {
    const { system, registry } = createSystem();
    const env = loadBot({ System: system, ...sandboxExtra });

    class FakeNetControl {
        constructor() { this.channels = new Map(); }
        sendMsg(payload, method, cb, service) {
            const r = server.handle(payload, method, service);
            if (r && cb) {
                cb({
                    meta: { error_code: r.code || 0, error_message: r.message || '' },
                    body: r.body || new Uint8Array(0)
                });
            }
            return true;
        }
        isNetWorking() { return true; }
        connect() { return true; }
    }

    // Sys 抓钩：先跑 NetControl.ts（安装 prototype 补丁），再跑 Oops.ts（暴露单例）
    defineAndRun({ system }, 'chunks:///_virtual/NetControl.ts', (exportFn) => {
        exportFn('NetControl', FakeNetControl);
    });
    defineAndRun({ system }, 'chunks:///_virtual/NetNode.ts', (exportFn) => {
        exportFn('NetNode', class FakeNetNode { send() { } });
    });
    defineAndRun({ system }, 'chunks:///_virtual/mygamepb.ts', (exportFn) => {
        exportFn('gamepb', { plantpb: {}, taskpb: {}, shoppb: {}, itempb: {}, animalpb: {}, homesteadpb: {} });
        exportFn('corepb', {});
        exportFn('gatepb', {});
    });
    defineAndRun({ system }, 'chunks:///_virtual/animalpb.ts', (exportFn) => exportFn('animalpb', {}));
    defineAndRun({ system }, 'chunks:///_virtual/ServiceMethodName.ts', (exportFn) => exportFn('PlantMethodName', {}));
    defineAndRun({ system }, 'chunks:///_virtual/Oops.ts', (exportFn) => {
        class Oops { }
        Oops.netWebSocket = new FakeNetControl();
        exportFn('oops', Oops);
    });
    defineAndRun({ system }, 'chunks:///_virtual/animal.ts', (exportFn) => exportFn('AnimalServiceClientImpl', function () { }));
    defineAndRun({ system }, 'chunks:///_virtual/homestead.ts', (exportFn) => exportFn('HomesteadServiceClientImpl', function () { }));
    defineAndRun({ system }, 'chunks:///_virtual/index.ts', (exportFn) => {
        exportFn('animalService', { rpc: { request() { } } });
    });

    return env;
}

// ---------------------------------------------------------------------------
// D. 用例
// ---------------------------------------------------------------------------
const results = [];
function test(name, fn) { results.push({ name, fn }); }

class InnerAudioMock {
    constructor() { this.raw = 0.6; this.writes = 0; this.plays = 0; }
    get volume() { return this.raw; }
    set volume(v) { this.writes++; this.raw = v; }
    play() { this.plays++; return this.raw; }
    destroy() { this.destroyed = true; }
}

test('headless boot silences inner audio but preserves logical gain, playback and destruction', () => {
    const wx = { createInnerAudioContext: () => new InnerAudioMock() };
    const { api, sandbox } = loadBot({ wx, __qqFarmHeadlessMute: true });
    const ctx = wx.createInnerAudioContext();
    assert.strictEqual(ctx.raw, 0);
    assert.strictEqual(ctx.volume, 0.6);
    ctx.volume = 0.34;
    assert.strictEqual(ctx.raw, 0);
    assert.strictEqual(ctx.volume, 0.34);
    ctx.raw = 1;
    assert.strictEqual(ctx.play(), 0);
    assert.strictEqual(ctx.plays, 1);
    assert.strictEqual(api.setHeadlessMute(false), false);
    assert.strictEqual(sandbox.__qqFarmHeadlessMute, false);
    assert.strictEqual(ctx.raw, 0.34);
    ctx.volume = 0.9;
    assert.strictEqual(api.setHeadlessMute(true), true);
    assert.strictEqual(ctx.raw, 0);
    ctx.destroy();
    const count = ctx.writes;
    api.setHeadlessMute(false);
    assert(ctx.destroyed);
    assert.strictEqual(ctx.writes, count);
});

test('foreground boot leaves game audio unchanged', () => {
    const qq = { createInnerAudioContext: () => new InnerAudioMock() };
    loadBot({ window: { qq } });
    const ctx = qq.createInnerAudioContext();
    assert.strictEqual(ctx.play(), 0.6);
    assert.strictEqual(ctx.writes, 0);
    ctx.volume = 0.4;
    assert.strictEqual(ctx.play(), 0.4);
});

test('plain and nonconfigurable inner audio properties still allow playback', () => {
    const qq = { createInnerAudioContext(configurable) {
        return Object.defineProperty({ play() { return this.volume; } }, 'volume',
            { configurable, writable: true, value: 0.7 });
    } };
    const { api } = loadBot({ __TT__GLOBAL__: { qq }, __qqFarmHeadlessMute: true });
    const plain = qq.createInnerAudioContext(true), fixed = qq.createInnerAudioContext(false);
    plain.volume = 2;
    assert.strictEqual(plain.volume, 1);
    assert.strictEqual(plain.play(), 0);
    assert.strictEqual(fixed.play(), 0);
    api.setHeadlessMute(false);
    assert.strictEqual(plain.play(), 1);
    assert.strictEqual(fixed.play(), 0.7);
});

test('WebAudio factory and constructors route through a reversible master gain', () => {
    class WebAudio {
        constructor() { this.real = this.destination = {}; }
        createGain() { return { gain: {}, connect(target) { this.target = target; } }; }
    }
    const wx = { createWebAudioContext: () => new WebAudio() };
    const { api, sandbox } = loadBot({ wx, AudioContext: WebAudio, webkitAudioContext: WebAudio,
        __qqFarmHeadlessMute: true });
    const contexts = [wx.createWebAudioContext(), new sandbox.AudioContext(), new sandbox.webkitAudioContext()];
    for (const ctx of contexts) {
        assert(ctx instanceof WebAudio);
        assert.strictEqual(ctx.destination.target, ctx.real);
        assert.strictEqual(ctx.destination.gain.value, 0);
    }
    api.setHeadlessMute(false);
    contexts.forEach(ctx => assert.strictEqual(ctx.destination.gain.value, 1));
    api.setHeadlessMute(true);
    contexts.forEach(ctx => assert.strictEqual(ctx.destination.gain.value, 0));
});

test('WebAudio suspension fallback defers resume while muted', async () => {
    const calls = [];
    const wx = { createWebAudioContext: () => ({ suspend() { calls.push('stop'); }, resume() { calls.push('go'); } }) };
    const { api } = loadBot({ wx, __qqFarmHeadlessMute: true });
    const ctx = wx.createWebAudioContext();
    await ctx.resume();
    assert.deepStrictEqual(calls, ['stop']);
    api.setHeadlessMute(false);
    assert.deepStrictEqual(calls, ['stop', 'go']);
});

function findCalls(calls, method) { return calls.filter((c) => c.method === method); }

const BRIDGE_TAG = '[QQFARM_BRIDGE]';
function decodeBridgeLine(line) {
    assert.ok(line.startsWith(BRIDGE_TAG));
    return JSON.parse(line.slice(BRIDGE_TAG.length));
}

function captureConsole() {
    const errors = [];
    const logs = [];
    return { errors, logs, console: { error: line => errors.push(line), log: line => logs.push(line) } };
}

test('Bridge: QQJSCore ACK short-circuits without any fallback output', () => {
    const capture = captureConsole();
    const calls = [];
    const fallbackCalls = [];
    const core = {
        invokeHandler(event, text, id) {
            calls.push({ event, text, id, receiver: this });
            return '{"ok":true}';
        }
    };
    const { api } = loadBot({
        QQJSCore: core,
        __qqfarmEmit: () => fallbackCalls.push('sync'),
        __ttObjdec__: { Triton: { Script: { _log: () => fallbackCalls.push('Triton') } } },
        console: capture.console
    });
    assert.deepStrictEqual(calls.map(call => JSON.parse(call.text).type), ['log', 'boot', 'status']);
    for (const call of calls) {
        assert.strictEqual(call.event, '__qqfarm_bridge__');
        assert.strictEqual(call.id, 0);
        assert.strictEqual(call.receiver, core);
    }
    assert.deepStrictEqual(fallbackCalls, []);
    assert.deepStrictEqual(capture.errors, []);
    assert.deepStrictEqual(capture.logs, []);
    assert.strictEqual(api.getDiagnostics().bridgeChannel, 'QQJSCore');
    assert.strictEqual(api.getDiagnostics().hasQQJSCore, true);
});

test('Bridge: absent QQJSCore falls back to __ttObjdec__.Triton.Script._log', () => {
    const capture = captureConsole();
    const calls = [];
    const script = { _log(line) { calls.push({ line, receiver: this }); } };
    const { api } = loadBot({ __ttObjdec__: { Triton: { Script: script } }, console: capture.console });
    assert.deepStrictEqual(calls.map(call => decodeBridgeLine(call.line).type), ['log', 'boot', 'status']);
    assert.ok(calls.every(call => call.receiver === script));
    assert.deepStrictEqual(capture.errors, []);
    assert.deepStrictEqual(capture.logs, []);
    assert.strictEqual(api.getDiagnostics().bridgeChannel, 'Triton._log');
    assert.strictEqual(api.getDiagnostics().hasTritonLog, true);
});

test('Bridge: nested Triton log works when native invokeHandler does not acknowledge', () => {
    const capture = captureConsole();
    const lines = [];
    const { api } = loadBot({
        __TT__GLOBAL__: {
            QQJSCore: { invokeHandler: () => '{"ok":false}' },
            __ttObjdec__: { Triton: { Script: { _log: line => lines.push(line) } } }
        },
        console: capture.console
    });
    assert.deepStrictEqual(lines.map(line => decodeBridgeLine(line).type), ['log', 'boot', 'status']);
    assert.deepStrictEqual(capture.errors, []);
    assert.strictEqual(api.getDiagnostics().bridgeChannel, 'Triton._log');
});

test('Bridge: console.error is preferred when native and Triton paths are absent', () => {
    const capture = captureConsole();
    const { api } = loadBot({ console: capture.console });
    assert.deepStrictEqual(capture.errors.map(line => decodeBridgeLine(line).type), ['log', 'boot', 'status']);
    assert.deepStrictEqual(capture.logs, []);
    const diag = api.getDiagnostics();
    assert.strictEqual(diag.bridgeChannel, 'console.error');
    assert.strictEqual(diag.hasQQJSCore, false);
    assert.strictEqual(diag.hasWeixinJSCore, false);
    assert.strictEqual(diag.hasTritonLog, false);
});

test('SystemJS: late named-register patch preserves the registry and module capture', () => {
    const { sandbox, api, logs } = loadBot();
    assert.strictEqual(sandbox.System, undefined);
    vm.runInContext(`
        function SystemJS() { this.registerRegistry = Object.create(null); }
        SystemJS.prototype.register = function (deps, declare) {
            this.baseArgs = Array.prototype.slice.call(arguments);
            return this.baseArgs;
        };
        globalThis.System = new SystemJS();
        (function () {
            var l = System.constructor.prototype;
            var s = l.register;
            l.register = function (id, deps, declare) {
                if (typeof id !== 'string') return s.apply(this, arguments);
                this.registerRegistry[id] = [deps, declare];
                return s.apply(this, arguments);
            };
        })();
    `, sandbox);

    const system = sandbox.System;
    assert.strictEqual(system.hasOwnProperty('register'), false);
    assert.strictEqual(api.getDiagnostics().systemCaptured, true);
    const deps = [];
    const anonymous = () => {};
    const extra = {};
    assert.deepStrictEqual(Array.from(system.register(deps, anonymous, extra)), [deps, anonymous, extra]);

    const netId = 'chunks:///_virtual/NetControl.ts';
    const oopsId = 'chunks:///_virtual/Oops.ts';
    const objectId = 'chunks:///_virtual/object-declaration.ts';
    class NetControl { sendMsg() { return this; } }
    const origSendMsg = NetControl.prototype.sendMsg;
    const oops = { netWebSocket: new NetControl() };
    const exportsObject = Object.assign(Object.create({ inherited: true }), { oops, version: 1 });
    function registerAndRun(id, exportArgs) {
        let declarationCalls = 0;
        let exportCalls = 0;
        const expectedReturn = {};
        const receiver = {};
        const declare = (exportFn) => {
            declarationCalls++;
            return { execute: () => exportFn.apply(receiver, exportArgs) };
        };
        const result = system.register(id, deps, declare, extra);
        const [registeredDeps, registeredDeclare] = system.registerRegistry[id];
        assert.strictEqual(registeredDeps, deps);
        assert.notStrictEqual(registeredDeclare, declare);
        assert.strictEqual(registeredDeclare.__qqfarmDeclared, true);
        assert.strictEqual(result, system.baseArgs);
        assert.deepStrictEqual(Array.from(result), [id, deps, registeredDeclare, extra],
            'base register receives the same wrapped declaration, not another wrapper');
        const record = registeredDeclare(function (...args) {
            exportCalls++;
            assert.strictEqual(this, receiver);
            assert.deepStrictEqual(args, exportArgs);
            return expectedReturn;
        });
        assert.strictEqual(record.execute(), expectedReturn);
        assert.strictEqual(declarationCalls, 1);
        assert.strictEqual(exportCalls, 1);
    }
    registerAndRun(netId, ['NetControl', NetControl]);
    registerAndRun(oopsId, [exportsObject]);
    const objectDeclaration = { execute: () => 'done' };
    const objectArgs = system.register(objectId, deps, objectDeclaration, extra);
    assert.deepStrictEqual(Array.from(objectArgs), [objectId, deps, objectDeclaration, extra]);
    assert.strictEqual(objectDeclaration.__qqfarmDeclared, true);
    assert.strictEqual(system.registerRegistry[objectId][1].execute(), 'done');

    const { state, getNetControl } = api.__internals;
    assert.deepStrictEqual(Object.keys(system.registerRegistry), [netId, oopsId, objectId]);
    assert.deepStrictEqual(Array.from(state.moduleIds), [netId, oopsId, objectId]);
    assert.strictEqual(state.modules[netId].NetControl, NetControl);
    assert.deepStrictEqual(Object.keys(state.modules[oopsId]), ['oops', 'version']);
    assert.strictEqual(state.modules[oopsId].version, 1);
    assert.strictEqual(state.oops, oops);
    assert.strictEqual(getNetControl(), oops.netWebSocket);
    assert.strictEqual(state.netControlSource, 'oops.netWebSocket');
    assert.notStrictEqual(NetControl.prototype.sendMsg, origSendMsg);
    assert.strictEqual(getNetControl().sendMsg(), oops.netWebSocket);
    assert.strictEqual(logs.filter(line => line.includes('"what":"NetControl"')).length, 1);
    assert.strictEqual(system.hasOwnProperty('register'), false);
});

test('诊断：System / NetControl / PB / mcboot 全部捕获', async () => {
    const server = makeServer();
    const env = bootFarm(server);
    assert.ok(env.api, '__qqFarmAuto 应已暴露');
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0 });
    const diag = env.api.getDiagnostics();
    assert.strictEqual(diag.systemCaptured, true, 'System.register 应被抓钩');
    assert.strictEqual(diag.netControl, true, 'NetControl 应被捕获');
    assert.strictEqual(diag.netControlSource, 'oops.netWebSocket');
    assert.strictEqual(diag.pb.gamepb, true, 'gamepb 应被捕获');
    assert.strictEqual(diag.mcboot.animal, true, 'mcboot animal.ts 应被捕获');
    assert.strictEqual(diag.mcboot.index, true, 'mcboot index.ts 应被捕获');
    assert.ok(diag.moduleCount >= 9, '模块计数应 >= 9');
    assert.strictEqual(diag.hasSystemGlobal, true);
    assert.deepStrictEqual(Array.from(diag.sampleModules), Array.from(env.api.__internals.state.moduleIds.slice(0, 10)));
});

function bootRpc(netControl) {
    const { system } = createSystem();
    const { api } = loadBot({
        System: system,
        // 禁用启动心跳，保留实际的请求超时与动作延迟。
        setTimeout: (fn, ms) => ms === 800 ? 0 : setTimeout(fn, ms)
    });
    defineAndRun({ system }, 'chunks:///_virtual/Oops.ts', (exportFn) => {
        exportFn('oops', { netWebSocket: netControl });
    });
    api.updateConfig({ enabled: false, rpcTimeoutMs: 200 });
    return api;
}

function probeRpc(api) {
    return api.__internals.rpc('test.Service', 'Probe', EMPTY, null, '测试请求');
}

const OK_MSG = { meta: { error_code: 0 }, body: EMPTY };

test('网络：sendMsg 返回 false 但序列号递增，等待异步回包', async () => {
    const server = makeServer();
    const ch = { _state: 4, _socket: { readyState: 1 }, clientSeq: 1 };
    const api = bootRpc({
        _channels: new Map([[0, ch]]),
        isNetWorking: channel => channel === 0,
        sendMsg(payload, method, cb, service) {
            ch.clientSeq++;
            const msg = method === 'Probe' ? OK_MSG : {
                meta: { error_code: 0 }, body: server.handle(payload, method, service).body
            };
            setImmediate(() => cb(msg));
            return false;
        }
    });
    assert.strictEqual((await probeRpc(api)).ok, true);
    const diag = api.getDiagnostics();
    assert.strictEqual(diag.channelState, 4);
    assert.strictEqual(diag.socketReadyState, 1);
    assert.strictEqual(diag.clientSeq, 2);
    api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0 });
    const summary = await api.runOnce('manual');
    assert.strictEqual(summary.harvested, 1, '巡检动作也应正常处理异步回包');
    assert.strictEqual(api.getDiagnostics().consecutiveErrors, 0);
});

test('网络：普通对象通道的序列号不变且返回 false，立即判定拒发', async () => {
    const ch = { _socket: { readyState: 1 }, clientSeq: 5 };
    const api = bootRpc({ _channels: { 0: ch }, sendMsg: () => false });
    let result;
    probeRpc(api).then(value => { result = value; });
    await Promise.resolve();
    assert.ok(result, '拒发不应等待回包或超时');
    assert.strictEqual(result.ok, false);
    assert.strictEqual(result.notReady, true);
    assert.strictEqual(result.error, '网络发送未成功（连接未就绪或服务器暂不可用）');
    assert.strictEqual(api.getDiagnostics().clientSeq, 5);
});

test('网络：未就绪时不发包，自动巡检跳过且不累计错误', async () => {
    const ch = { _socket: { readyState: 1 }, clientSeq: 1 };
    let sends = 0;
    let working = false;
    const nc = {
        _channels: new Map([[0, ch]]),
        isNetWorking: channel => working && channel === 0,
        sendMsg() { sends++; }
    };
    const api = bootRpc(nc);
    const result = await probeRpc(api);
    assert.strictEqual(result.ok, false);
    assert.strictEqual(result.notReady, true);
    assert.strictEqual((await api.runOnce('auto')).skipped, '网络未就绪');
    assert.strictEqual(api.getDiagnostics().consecutiveErrors, 0);

    working = true;
    ch._socket.readyState = 3;
    assert.strictEqual((await probeRpc(api)).notReady, true, '已关闭的套接字不可发包');
    assert.strictEqual(api.getDiagnostics().socketReadyState, 3);
    nc._channels.delete(0);
    assert.strictEqual((await probeRpc(api)).notReady, true, '缺少通道 0 时不可发包');
    assert.strictEqual(api.getDiagnostics().channelState, -1);
    assert.strictEqual(api.getDiagnostics().socketReadyState, -1);
    assert.strictEqual(api.getDiagnostics().clientSeq, -1);
    assert.strictEqual(sends, 0);
});

test('网络：序列号未知时返回 false 仍等待回包或超时', async () => {
    const nc = { sendMsg: (_, __, cb) => { setImmediate(() => cb(OK_MSG)); return false; } };
    const api = bootRpc(nc);
    assert.strictEqual((await probeRpc(api)).ok, true);
    nc.sendMsg = () => false;
    api.updateConfig({ enabled: false, rpcTimeoutMs: 10 });
    const result = await probeRpc(api);
    assert.strictEqual(result.ok, false);
    assert.strictEqual(result.error, '请求超时');
    assert.strictEqual(result.notReady, undefined);
});

test('网络：已同步收到回包时忽略未递增的序列号与 false 返回值', async () => {
    const api = bootRpc({
        _channels: { 0: { _socket: { readyState: 1 }, clientSeq: 5 } },
        sendMsg: (_, __, cb) => { cb(OK_MSG); return false; }
    });
    assert.strictEqual((await probeRpc(api)).ok, true);
});

test('农场：收菜/铲枯/照料/补种/出售 全链路', async () => {
    const server = makeServer();
    const env = bootFarm(server);
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0, farm: { sell: true } });
    const summary = await env.api.runOnce('test');
    assert.ok(!summary.skipped, '不应跳过');
    assert.strictEqual(summary.lands, 6);

    const SVC_PLANT = 'gamepb.plantpb.PlantService';
    const allLands = findCalls(server.calls, 'AllLands');
    assert.strictEqual(allLands.length, 3, '收获后及铲除/补种后分别刷新地块');
    assert.ok(allLands.every(c => c.service === SVC_PLANT));

    const harvest = findCalls(server.calls, 'Harvest');
    assert.strictEqual(harvest.length, 1, '应发一次 Harvest');
    assert.deepStrictEqual(PBQ.ints(harvest[0].m, 1), [1], '只收成熟地块 1');

    const remove = findCalls(server.calls, 'RemovePlant');
    assert.deepStrictEqual(PBQ.ints(remove[0].m, 1), [2], '只铲枯萎地块 2');

    assert.deepStrictEqual(PBQ.ints(findCalls(server.calls, 'WaterLand')[0].m, 1), [3]);
    assert.deepStrictEqual(PBQ.ints(findCalls(server.calls, 'WeedOut')[0].m, 1), [3]);
    assert.deepStrictEqual(PBQ.ints(findCalls(server.calls, 'Insecticide')[0].m, 1), [3]);

    const plant = findCalls(server.calls, 'Plant');
    assert.strictEqual(plant.length, 1);
    assert.deepStrictEqual(plantItems(plant[0]), [[20101, [4]], [20101, [5]], [20101, [2]]],
        '空地 4/5 和已铲除的地块 2 都应各自补种背包种子 20101');
    for (const item of PBQ.subs(plant[0].m, 2)) assert.deepStrictEqual(item[2].map(e => e.w), [2]);

    const sell = findCalls(server.calls, 'Sell');
    assert.strictEqual(sell.length, 1);
    const soldItems = PBQ.subs(sell[0].m, 1);
    assert.strictEqual(soldItems.length, 1);
    assert.strictEqual(PBQ.num(soldItems[0], 1), 1001);
    assert.strictEqual(PBQ.num(soldItems[0], 2), 5);
    assert.strictEqual(sell[0].service, 'gamepb.itempb.ItemService');

    assert.strictEqual(summary.harvested, 1);
    assert.strictEqual(summary.removed, 1);
    assert.strictEqual(summary.planted, 3);
});

test('农场：收获后变枯萎和变空的地块在同轮铲除、补种', async () => {
    const server = makeServer();
    const env = bootFarm({
        handle(payload, method, service) {
            const reply = server.handle(payload, method, service);
            if (method !== 'AllLands') return reply;
            const harvested = server.stats.harvest > 0;
            const lands = new W()
                .msg(1, buildLand(1, true, buildPlant(harvested ? 7 : 6)))
                .msg(1, buildLand(2, true, harvested ? null : buildPlant(6)))
                .msg(1, buildLand(3, true, buildPlant(7)))
                .msg(1, buildLand(4, true, null))
                .msg(1, buildLand(5, true, buildPlant(harvested ? 2 : 6)));
            if (harvested) lands.msg(1, buildLand(2, true, null)); // 重复地块不得重复补种
            return { code: 0, body: lands.finish() };
        }
    });
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0,
        farm: { dailyTask: false, activeChest: false }, ranch: { enabled: false } });
    const summary = await env.api.runOnce('test');
    assert.deepStrictEqual(server.calls.filter(c => c.service === 'gamepb.plantpb.PlantService').map(c => c.method),
        ['AllLands', 'Harvest', 'AllLands', 'RemovePlant', 'Plant', 'AllLands']);
    assert.deepStrictEqual(PBQ.ints(findCalls(server.calls, 'Harvest')[0].m, 1), [1, 2, 5]);
    assert.deepStrictEqual(PBQ.ints(findCalls(server.calls, 'RemovePlant')[0].m, 1).sort(), [1, 3]);
    assert.deepStrictEqual(plantItems(findCalls(server.calls, 'Plant')[0]).flatMap(([, ids]) => ids).sort(), [1, 2, 3, 4]);
    assert.strictEqual(summary.harvested, 3);
    assert.strictEqual(summary.removed, 2);
    assert.strictEqual(summary.planted, 4);
});

test('农场：收获后刷新失败或为空时保留原地块，铲除失败时不补种枯萎地块', async () => {
    for (const removeFails of [false, true]) {
        const server = makeServer();
        const env = bootFarm({
            handle(payload, method, service) {
                const reply = server.handle(payload, method, service);
                if (method === 'AllLands' && server.stats.allLands === 2) {
                    return { code: removeFails ? 0 : 7, body: EMPTY };
                }
                if (method === 'RemovePlant' && removeFails) return { code: 7, body: EMPTY };
                return reply;
            }
        });
        env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0, ranch: { enabled: false } });
        const summary = await env.api.runOnce('test');
        assert.strictEqual(server.stats.allLands, 3);
        assert.deepStrictEqual(PBQ.ints(findCalls(server.calls, 'RemovePlant')[0].m, 1), [2]);
        assert.deepStrictEqual(plantItems(findCalls(server.calls, 'Plant')[0]).flatMap(([, ids]) => ids),
            removeFails ? [4, 5] : [4, 5, 2]);
        assert.strictEqual(summary.removed, removeFails ? 0 : 1);
    }
});

test('农场每日任务：只领 task_type=2 且已完成的奖励 + 活跃度宝箱', async () => {
    const server = makeServer();
    const env = bootFarm(server);
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0 });
    await env.api.runOnce('test');

    const batch = findCalls(server.calls, 'BatchClaimTaskReward');
    // 农场（scene=1）与牧场（scene=2）各一次批量领取
    const farmBatch = batch.filter((c) => PBQ.ints(c.m, 1).includes(11));
    assert.strictEqual(farmBatch.length, 1, '农场任务应发一次批量领取');
    assert.deepStrictEqual(PBQ.ints(farmBatch[0].m, 1), [11], '仅 id=11（task_type=2 且已完成且未领）');
    assert.strictEqual(farmBatch[0].method, 'BatchClaimTaskReward');
    assert.strictEqual(farmBatch[0].service, 'gamepb.taskpb.TaskService');

    const daily = findCalls(server.calls, 'ClaimDailyReward');
    assert.strictEqual(daily.length, 2, '应分别领取日活跃(1)与周活跃(2)宝箱');
    assert.strictEqual(PBQ.num(daily[0].m, 1), 1, 'active type=1');
    assert.deepStrictEqual(PBQ.ints(daily[0].m, 2), [1], '仅领取已达成的日活跃 point_id=1（status=1）');
    assert.strictEqual(PBQ.num(daily[1].m, 1), 2, 'active type=2');
    assert.deepStrictEqual(PBQ.ints(daily[1].m, 2), [9], '领取已达成的周活跃 point_id=9（status=1）');
});

test('牧场：收获动物/货架 + 清扫 + 喂食 + 添草', async () => {
    const server = makeServer();
    const env = bootFarm(server);
    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/GlobalData.ts', (exportFn) => {
        exportFn('GlobalData', { selfModel: { gid: HOST_GID } });
    });
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0 });
    await env.api.runOnce('test');

    const detail = findCalls(server.calls, 'GetRanchDetail');
    assert.strictEqual(detail.length, 2);
    assert.strictEqual(detail[0].service, 'gamepb.animalpb.AnimalService');
    assert.strictEqual(PBQ.num(detail[0].m, 1), 0, 'GetRanchDetail 保留 host_gid=0');

    const hr = findCalls(server.calls, 'HarvestRanch');
    assert.strictEqual(hr.length, 2, '动物与货架各一次');
    const animalOp = hr.find((c) => PBQ.num(c.m, 3) === 3);
    const shelfOp = hr.find((c) => PBQ.num(c.m, 3) === 2);
    assert.ok(animalOp, '应有 op=3（动物）');
    assert.ok(shelfOp, '应有 op=2（货架）');
    for (const call of [animalOp, shelfOp]) {
        assert.deepStrictEqual(PBQ.ints(call.m, 2), [9001], 'ranch_inst_ids');
        assert.deepStrictEqual(Object.keys(call.m), ['2', '3'], '不得发送 animals 或 shelves 字段');
    }

    const clean = findCalls(server.calls, 'CleanAllRanch');
    assert.strictEqual(clean.length, 1);
    assert.strictEqual(PBQ.num(clean[0].m, 1), HOST_GID);
    assert.deepStrictEqual(PBQ.ints(clean[0].m, 2), [9001]);
    assert.strictEqual(clean[0].service, 'gamepb.animalpb.RanchService');

    assert.strictEqual(findCalls(server.calls, 'StrokeAnimal').length, 0);
    assert.strictEqual(env.api.getDiagnostics().consecutiveErrors, 0);
    assert.strictEqual(env.api.getDiagnostics().tripped, false);

    const feed = findCalls(server.calls, 'FeedAnimal');
    assert.strictEqual(feed.length, 1);
    assert.strictEqual(PBQ.num(feed[0].m, 2), 1, 'bucket_type=1(有机)');
    const fed = PBQ.subs(feed[0].m, 1);
    assert.strictEqual(PBQ.num(fed[0], 2), 7002, '只喂 grass_blocked 的动物');

    assert.strictEqual(findCalls(server.calls, 'GetBuildingList')[0].service, 'gamepb.homesteadpb.HomesteadService');
    const facilities = findCalls(server.calls, 'GetFacilityDetail');
    assert.ok(facilities.length && facilities.every(c => PBQ.num(c.m, 2) === HOST_GID));
    const addFeed = findCalls(server.calls, 'AddFeed');
    assert.strictEqual(addFeed.length, 1);
    assert.strictEqual(PBQ.num(addFeed[0].m, 1), 8101, '草料机实例 ID');
    assert.strictEqual(PBQ.num(addFeed[0].m, 2), 10, 'add_count');
    assert.strictEqual(PBQ.num(addFeed[0].m, 3), 0, 'use_gold=false');
    assert.strictEqual(PBQ.num(addFeed[0].m, 4), 0, '自家草料机添草 host_gid=0');
    assert.strictEqual(addFeed[0].service, 'gamepb.homesteadpb.FeedMachineService');
});

test('牧场收获：动物和货架只发送各自有产物的棚舍且棚舍不重复', async () => {
    const server = makeServer();
    const env = bootFarm({
        handle(payload, method, service) {
            const reply = server.handle(payload, method, service);
            if (method !== 'GetRanchDetail') return reply;
            const animalRanch = new W().int(1, 9001)
                .msg(4, buildAnimal(9001, 0, 7001, 101, 5, { canHarvest: true }))
                .msg(4, buildAnimal(9001, 1, 7002, 101, 5, { canHarvest: true }))
                .msg(7, new W().int(1, 1).int(3, 3)); // 有余量但不可收取
            const shelfRanch = new W().int(1, 9002)
                .msg(4, buildAnimal(9002, 0, 7003, 101, 5)) // 成熟但不可收获
                .msg(7, new W().int(1, 1).bool(4, true))
                .msg(7, new W().int(1, 2).bool(4, true));
            const idleRanch = new W().int(1, 9003);
            return { code: 0, body: new W().msg(1, animalRanch).msg(1, shelfRanch).msg(1, idleRanch).finish() };
        }
    });
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0, farm: { enabled: false },
        ranch: { cleanStroke: false, feed: false, dailyTask: false } });
    const summary = await env.api.runOnce('test');
    const calls = findCalls(server.calls, 'HarvestRanch');
    assert.deepStrictEqual(calls.map(c => PBQ.num(c.m, 3)), [3, 2]);
    assert.deepStrictEqual(calls.map(c => PBQ.ints(c.m, 2)), [[9001], [9002]]);
    for (const call of calls) assert.deepStrictEqual(Object.keys(call.m), ['2', '3']);
    assert.strictEqual(summary.ranchHarvested, 4);
});

test('牧场：GID 缺失或迟到时均只清扫，不对自家 strokable 动物调用 StrokeAnimal', async () => {
    const server = makeServer();
    const env = bootFarm(server);
    const globalData = { selfModel: null };
    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/GlobalData.ts', (exportFn) => {
        exportFn('GlobalData', globalData);
    });
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0, farm: { enabled: false },
        ranch: { place: false, harvest: false, feed: false, dailyTask: false } });
    const withoutGid = await env.api.runOnce('test');
    assert.strictEqual(withoutGid.ranchCleaned, 1);
    assert.strictEqual(findCalls(server.calls, 'StrokeAnimal').length, 0);

    globalData.selfModel = { gid: String(HOST_GID) };
    const withGid = await env.api.runOnce('test');
    assert.strictEqual(withGid.ranchCleaned, 1);
    assert.strictEqual(findCalls(server.calls, 'CleanAllRanch').length, 2);
    assert.strictEqual(findCalls(server.calls, 'StrokeAnimal').length, 0);
    assert.strictEqual(env.api.getDiagnostics().consecutiveErrors, 0);
    assert.strictEqual(env.api.getDiagnostics().tripped, false);
});

test('牧场每日任务：global_scene_id=2 且 task_type=5', async () => {
    const server = makeServer();
    const env = bootFarm(server);
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0 });
    await env.api.runOnce('test');

    const taskInfos = findCalls(server.calls, 'TaskInfo');
    const scenes = taskInfos.map((c) => PBQ.num(c.m, 1, 0));
    assert.ok(scenes.includes(1), '农场任务 scene=1');
    assert.ok(scenes.includes(2), '牧场任务 scene=2');

    const batch = findCalls(server.calls, 'BatchClaimTaskReward');
    const ids = batch.reduce((acc, c) => acc.concat(PBQ.ints(c.m, 1)), []);
    assert.ok(ids.includes(11), '农场任务 11 应被领取');
    assert.ok(ids.includes(21), '牧场任务 21 应被领取');
    assert.ok(!ids.includes(12), '未完成任务 12 不应领取');
    assert.ok(!ids.includes(13), '已领取任务 13 不应重复领取');
    assert.ok(!ids.includes(14), '非 2/5 类型任务不应领取');
    assert.ok(!ids.includes(22), '牧场非 5 类型任务不应领取');
});

test('未登录（未捕获 NetControl）时优雅跳过并给出中文提示', async () => {
    const { system } = createSystem();
    const env = loadBot({ System: system });
    const res = await env.api.runOnce('test');
    assert.strictEqual(res.skipped, true);
    const text = env.logs.join('\n');
    assert.ok(/未捕获游戏网络通道|尚未捕获游戏网络通道/.test(text), '应输出中文提示');
});

test('熔断保护：达到五次错误只触发一次，阻止后续请求并允许手动重试', async () => {
    const server = makeServer();
    const methods = [];
    let working = true;
    let fail = true;
    const api = bootRpc({
        isNetWorking: () => working,
        sendMsg(payload, method, cb, service) {
            methods.push(method);
            if (fail && method !== 'AllLands') {
                cb({ meta: { error_code: 7, error_message: '服务端拒绝' }, body: EMPTY });
            } else {
                cb({ meta: { error_code: 0 }, body: server.handle(payload, method, service).body });
            }
            return true;
        }
    });
    api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0, errorThreshold: 5 });
    api.startLoop();
    await api.runOnce('auto');
    const diag = api.getDiagnostics();
    assert.strictEqual(diag.consecutiveErrors, 5);
    assert.strictEqual(diag.tripped, true);
    assert.strictEqual(diag.running, false);
    assert.deepStrictEqual(methods, ['AllLands', 'Harvest', 'RemovePlant', 'WaterLand', 'WeedOut', 'Insecticide'],
        '熔断后不得查询背包、领取任务或进入牧场');
    assert.deepStrictEqual(Array.from(diag.logs, entry => entry.msg).filter(msg => msg.includes('连续错误达到')),
        ['连续错误达到 5 次，已自动暂停巡检（熔断保护）']);
    assert.strictEqual((await api.runOnce('auto')).skipped, true);
    assert.strictEqual(methods.length, 6);

    // 即使网络尚未恢复，手动触发也应在发包前清除熔断状态。
    working = false;
    assert.strictEqual((await api.runOnce('manual')).skipped, '网络未就绪');
    assert.strictEqual(api.getDiagnostics().consecutiveErrors, 0);
    assert.strictEqual(api.getDiagnostics().tripped, false);
    assert.strictEqual(methods.length, 6);

    working = true;
    fail = false;
    assert.strictEqual((await api.runOnce('manual')).harvested, 1);
    assert.strictEqual(api.getDiagnostics().consecutiveErrors, 0);
});

test('熔断保护：添草失败触发熔断后不再探测草料机或领取牧场任务', async () => {
    const server = makeServer();
    const env = bootFarm({
        handle(payload, method, service) {
            const reply = server.handle(payload, method, service);
            return method === 'AddFeed' ? { code: 7, body: EMPTY, message: '服务端拒绝' } : reply;
        }
    });
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0, errorThreshold: 1 });
    await env.api.runOnce('manual');
    const diag = env.api.getDiagnostics();
    assert.strictEqual(diag.tripped, true);
    assert.strictEqual(diag.consecutiveErrors, 1);
    assert.strictEqual(findCalls(server.calls, 'GetFacilityDetail').length, 1);
    assert.strictEqual(server.calls.at(-1).method, 'AddFeed');
});

test('账号标识：读取诊断时可发现登录后才填入的 selfModel.gid', () => {
    const { system } = createSystem();
    const { api } = loadBot({ System: system });
    const selfModel = { gid: 0 };
    defineAndRun({ system }, 'chunks:///_virtual/SelfModel.ts', exportFn => exportFn('selfModel', selfModel));
    assert.strictEqual(api.getDiagnostics().hostGid, 0);
    selfModel.gid = HOST_GID;
    assert.strictEqual(api.getDiagnostics().hostGid, HOST_GID);
    const diag = api.getDiagnostics();
    assert.strictEqual(diag.hostGid, HOST_GID);
    assert.strictEqual(diag.logs.filter(entry => entry.msg === '已从 selfModel 获取自己的 GID（用于牧场归属）').length, 1);
});

test('账号标识：无效的顶层和具名导出不阻止读取默认导出的 GID', () => {
    const { system } = createSystem();
    const { api } = loadBot({ System: system });
    defineAndRun({ system }, 'chunks:///_virtual/GlobalData.ts', exportFn => {
        exportFn({ selfModel: { gid: 1 }, GlobalData: { selfModel: { gid: 10000 } },
            default: { selfModel: { gid: HOST_GID } } });
    });
    assert.strictEqual(api.__internals.state.hostGid, HOST_GID);
});

test('账号标识：未刷新诊断时也能在牧场阶段前发现 selfModel.gid', async () => {
    const server = makeServer();
    let env;
    env = bootFarm({
        handle(payload, method, service) {
            if (method === 'GetRanchDetail') {
                assert.strictEqual(env.api.__internals.state.hostGid, HOST_GID);
            }
            return server.handle(payload, method, service);
        }
    });
    const selfModel = { gid: 0 };
    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/SelfModel.ts', exportFn => exportFn('selfModel', selfModel));
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0 });
    selfModel.gid = HOST_GID;
    assert.strictEqual(env.api.__internals.state.hostGid, 0);
    const summary = await env.api.runOnce('manual');
    assert.strictEqual(summary.ranchRanches, 1);
    assert.strictEqual(env.api.getDiagnostics().hostGid, HOST_GID);
});

test('注入幂等：重复求值不会重复挂钩或重复发送', async () => {
    const server = makeServer();
    const env = bootFarm(server);
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0 });
    // 再次执行同一脚本（模拟 evaluateJs 被调用多次）
    vm.runInContext(BOT_SRC, env.sandbox, { filename: 'qqfarm_bot.js' });
    const api2 = env.sandbox.__qqFarmAuto;
    assert.strictEqual(api2, env.api, '不应重建 API 对象');
    await api2.runOnce('test');
    assert.deepStrictEqual(server.calls.map(c => c.method).filter(m => m === 'AllLands' || m === 'Harvest'),
        ['AllLands', 'Harvest', 'AllLands', 'AllLands'], '只执行一轮，含初始读取和两次刷新');
});

test('配置同步：updateConfig 生效并影响执行分支', async () => {
    const server = makeServer();
    const env = bootFarm(server);
    env.api.updateConfig({
        enabled: false, delayMin: 0, delayMax: 0,
        farm: { harvest: false, removeDead: false, care: false, plant: false, sell: false, dailyTask: false, petTravel: false },
        ranch: { enabled: false, harvest: false, place: false, feed: false, cleanStroke: false, dailyTask: false },
        welfare: { mallDailyFree: false, dailyShare: false, mysteryShop: false, rareShop: false, autoActivity: false, claimMail: false }
    });
    await env.api.runOnce('test');
    assert.strictEqual(server.calls.length, 0, '全部关闭时不应发送任何请求');
    const diag = env.api.getDiagnostics();
    assert.strictEqual(diag.config.farm.harvest, false);
    assert.strictEqual(diag.config.ranch.enabled, false);
});

test('桥接输出：console.log 带 [QQFARM_BRIDGE] 前缀且不含敏感信息', async () => {
    const server = makeServer();
    const env = bootFarm(server);
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0 });
    await env.api.runOnce('test');
    const bridged = env.logs.filter((l) => l.includes('[QQFARM_BRIDGE]'));
    assert.strictEqual(env.api.getDiagnostics().bridgeChannel, 'console.log');
    assert.ok(bridged.length > 0, '应通过桥接通道上报');
    let parsed = 0;
    for (const line of bridged) {
        const idx = line.indexOf('[QQFARM_BRIDGE]');
        const json = line.slice(idx + '[QQFARM_BRIDGE]'.length);
        const obj = JSON.parse(json);
        assert.ok(obj && typeof obj.type === 'string');
        parsed++;
    }
    assert.ok(parsed > 0);
    const all = env.logs.join('\n').toLowerCase();
    assert.ok(!all.includes('token='), '不得输出 token');
    assert.ok(!all.includes('cookie'), '不得输出 cookie');
});

test('PB 编解码：请求字节可被独立实现解析（往返一致）', async () => {
    const server = makeServer();
    const env = bootFarm(server);
    env.api.updateConfig({ enabled: false, delayMin: 0, delayMax: 0 });
    await env.api.runOnce('test');
    // 用独立实现重新解析每条请求，确认结构完整（无非法 wire type）
    for (const c of server.calls) {
        assert.ok(typeof c.method === 'string' && c.method.length > 0);
        assert.ok(typeof c.service === 'string' && c.service.startsWith('gamepb.'));
        assert.ok(c.m && typeof c.m === 'object');
    }
});

// New features use separately constructed protobuf fixtures, not the bot's writer.
const WELFARE_OFF = { mallDailyFree: false, dailyShare: false, mysteryShop: false, rareShop: false, autoActivity: false, claimMail: false };
const FARM_OFF = { harvest: false, removeDead: false, care: false, plant: false, sell: false, dailyTask: false, petTravel: false };
const RANCH_OFF = { enabled: false, harvest: false, place: false, feed: false, cleanStroke: false, upgrade: false, dailyTask: false };
function scenario(handlers, config = {}, sandboxExtra) {
    const calls = [];
    const env = bootFarm({ handle(payload, method, service) {
        const call = { method, service, m: parse(payload), bytes: Array.from(payload) };
        calls.push(call);
        const handler = handlers[method];
        if (!handler) return { code: 404, body: EMPTY, message: 'unexpected ' + method };
        const result = handler(call);
        return result instanceof Uint8Array ? { code: 0, body: result } : result;
    }}, sandboxExtra);
    env.api.updateConfig({
        enabled: false, delayMin: 0, delayMax: 0, errorThreshold: 1,
        farm: FARM_OFF, ranch: RANCH_OFF, welfare: WELFARE_OFF, ...config
    });
    return { ...env, calls, run: () => env.api.runOnce('test') };
}
function exposeTables(env, tables) {
    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/TestConfig.ts', exportFn => {
        exportFn('configFactory', { getConfig: name => tables[name] });
    });
}
function bagReply(items) {
    const bag = new W();
    items.forEach(([id, count]) => bag.msg(1, buildItem(id, count)));
    return new W().msg(1, bag).finish();
}
function emptyLands(levels) {
    const w = new W();
    levels.forEach((level, i) => w.msg(1, buildLand(i + 1, true, null, level)));
    return w.finish();
}
function profile(id, type) { return new W().int(1, id).int(3, type); }
function shopGoods(id, item, price, { unlocked = true, limit = 0, bought = 0 } = {}) {
    return new W().int(1, id).int(2, bought).int(3, price).int(4, limit).bool(5, unlocked).int(6, item).int(7, 1);
}
function plantItems(call) {
    return PBQ.subs(call.m, 2).map(p => [PBQ.num(p, 1), PBQ.ints(p, 2)]);
}

// Native adapters are installed through the same SystemJS capture path used in the game.
function exposeVisualModule(env, name, value, key = name) {
    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/' + name + '.ts', exportFn => exportFn(key, value));
}
function exposeFarmVisuals(env, overrides = {}) {
    const state = env.api.__internals.state;
    const trace = [], events = [];
    const playerId = { toNumber: () => HOST_GID };
    const lands = [{ id: 1, native: true }], limits = [{ operation: 1 }], bag = { items: [{ id: 7 }] };
    const model = {
        isOwerFarm: true, player_id: playerId, host_type: 3,
        setOperationLimits(value) { trace.push(['limits', value]); },
        ...overrides.model
    };
    exposeVisualModule(env, 'SingletonModuleComp', { farm: { FarmModel: model } }, 'smc');
    exposeVisualModule(env, 'ItemManager', { ins: {
        updateItemInfo(value) { trace.push(['bag', value]); }, ...overrides.items
    }});
    exposeVisualModule(env, 'TaskManager', { ins: {
        requestTaskData() { trace.push(['task']); }, ...overrides.tasks
    }});
    state.oops.message = {
        dispatchEvent(...args) { events.push(args); }, ...overrides.message
    };
    state.gamepb.plantpb.AllLandsReply = { decode(bytes) {
        trace.push(['decodeLands', bytes]);
        return { lands, operation_limits: limits };
    }, ...overrides.landsReply };
    state.gamepb.itempb.BagReply = { decode(bytes) {
        trace.push(['decodeBag', bytes]);
        return { item_bag: bag };
    }, ...overrides.bagReply };
    return { state, model, playerId, lands, limits, bag, trace, events };
}
function settleVisuals() { return new Promise(resolve => setImmediate(resolve)); }
function harvestVisualScenario(config = {}) {
    const ready = new W().msg(1, buildLand(1, true, buildPlant(6), 1)).finish();
    const settled = emptyLands([3]);
    const bagBytes = bagReply([[7, 2]]);
    let seen = 0;
    const env = scenario({ AllLands: () => ++seen === 1 ? ready : settled, Harvest: () => EMPTY, Bag: () => bagBytes }, {
        farm: { ...FARM_OFF, harvest: true }, ...config
    });
    return { ...env, settled, bagBytes };
}

test('Visual sync: harvest refreshes native land objects, bag and task; preserves Long identity', async () => {
    const env = harvestVisualScenario();
    const ui = exposeFarmVisuals(env);
    assert.strictEqual((await env.run()).harvested, 1);
    await settleVisuals();
    assert.deepStrictEqual(env.calls.map(c => c.method), ['AllLands', 'Harvest', 'AllLands', 'Bag']);
    assert.strictEqual(findCalls(env.calls, 'Bag')[0].service, 'gamepb.itempb.ItemService');
    assert.deepStrictEqual(Array.from(ui.trace.find(([step]) => step === 'decodeLands')[1]), Array.from(env.settled));
    assert.deepStrictEqual(Array.from(ui.trace.find(([step]) => step === 'decodeBag')[1]), Array.from(env.bagBytes));
    assert.strictEqual(ui.trace.find(([step]) => step === 'limits')[1], ui.limits);
    assert.strictEqual(ui.trace.find(([step]) => step === 'bag')[1], ui.bag);
    assert.strictEqual(ui.trace.filter(([step]) => step === 'task').length, 1);
    assert.deepStrictEqual(ui.events.map(([name]) => name), ['LANDS_UPDATED', 'FORCE_REFRESH_PLANT_DETAIL']);
    assert.strictEqual(ui.events[0][1].lands, ui.lands);
    assert.strictEqual(ui.events[0][1].hostGid, ui.playerId);
    assert.strictEqual(ui.events[0][1].host_type, 3);
    assert.strictEqual(ui.events[1][1], null);
    assert.strictEqual(ui.state.latestLands[0].level, 3);
    assert.strictEqual(env.logs.filter(line => line.includes('已同步刷新游戏画面（农场土地、仓库、任务）')).length, 1);
});

test('Visual sync: care and planting mark writes; care alone does not reload the bag', async () => {
    let watered = false;
    const dry = () => new W().msg(1, buildLand(1, true, buildPlant(4, 1), 1)).finish();
    const env = scenario({ AllLands: dry, WaterLand: () => { watered = true; return EMPTY; } }, {
        farm: { ...FARM_OFF, care: true }
    });
    const ui = exposeFarmVisuals(env, { model: { player_id: 0 } });
    for (const round of [1, 2]) {
        assert.strictEqual((await env.run()).watered, 1);
        await settleVisuals();
        assert.strictEqual(findCalls(env.calls, 'AllLands').length, round * 2);
    }
    assert.strictEqual(watered, true);
    assert.strictEqual(findCalls(env.calls, 'Bag').length, 0);
    assert.strictEqual(ui.events[0][1].hostGid, 0);

    const planting = scenario({ AllLands: () => emptyLands([1]), Bag: () => bagReply([[20101, 1]]),
        GetBag: () => EMPTY, ShopProfiles: () => EMPTY, Plant: () => EMPTY }, {
        farm: { ...FARM_OFF, plant: true }, plantStrategy: 'fixed', seedId: 20101
    });
    const plantUi = exposeFarmVisuals(planting);
    assert.strictEqual((await planting.run()).planted, 1);
    await settleVisuals();
    assert.strictEqual(plantUi.events[0][0], 'LANDS_UPDATED');
    assert.strictEqual(plantUi.trace.filter(([step]) => step === 'bag').length, 1);
});

test('Visual sync: skips friend farm land refresh, not bag or task', async () => {
    const env = harvestVisualScenario();
    const ui = exposeFarmVisuals(env, { model: { isOwerFarm: false } });
    assert.strictEqual((await env.run()).harvested, 1);
    await settleVisuals();
    assert.strictEqual(findCalls(env.calls, 'AllLands').length, 1);
    assert.deepStrictEqual(ui.events, []);
    assert.deepStrictEqual(ui.trace.map(([step]) => step), ['task', 'decodeBag', 'bag']);
});

test('Visual sync: rechecks farm ownership when the native refresh reply arrives', async () => {
    const env = harvestVisualScenario();
    const ui = exposeFarmVisuals(env);
    const nc = ui.state.netControl;
    const send = nc.sendMsg;
    let answer, reads = 0;
    nc.sendMsg = function (payload, method, cb, service) {
        if (method === 'AllLands' && ++reads === 2) {
            answer = () => send.call(this, payload, method, cb, service);
            return true;
        }
        return send.call(this, payload, method, cb, service);
    };
    assert.strictEqual((await env.run()).harvested, 1);
    assert.strictEqual(typeof answer, 'function');
    ui.model.isOwerFarm = false;
    answer();
    await settleVisuals();
    assert.deepStrictEqual(ui.events, []);
    assert.ok(!ui.trace.some(([step]) => step === 'decodeLands' || step === 'limits'));
    assert.strictEqual(ui.state.latestLands[0].level, 1);
});

test('Visual sync: refreshes own ranch and dedupes grass machines; falls back or skips as appropriate', async () => {
    for (const mode of ['poll', 'poll-fail', 'fallback', 'friend', 'unloaded']) {
        const ids = [8101, 8101];
        const env = scenario({
            GetRanchDetail: () => new W().msg(1, ranchDetail(9001, 2, 1, [])).finish(),
            GetBuildingList: () => {
                const w = new W();
                ids.forEach(id => w.msg(1, new W().int(1, id).int(2, 5).int(3, 1)));
                return w.finish();
            },
            GetFacilityDetail: () => new W().msg(1, new W().msg(21, new W().int(8, 1).bool(7, true))).finish(),
            AddFeed: () => EMPTY
        }, { ranch: { ...RANCH_OFF, enabled: true, feed: true } });
        const trace = [];
        if (mode !== 'unloaded') exposeVisualModule(env, 'RanchDataHelper', {
            getCurrentHostGid: () => mode === 'friend' ? 777 : 0, getEpoch: () => 42
        });
        if (mode !== 'fallback') exposeVisualModule(env, 'RanchPollHelper', { async pollNow() {
            trace.push('poll');
            if (mode === 'poll-fail') throw Error('poll');
        }});
        exposeVisualModule(env, 'AnimalSyncHelper', { async getRanchDetail({ hostGid, requestSeq }) {
            trace.push(['detail', hostGid, requestSeq]);
            return {};
        }});
        exposeVisualModule(env, 'GrassMachineSyncHelper', { async refreshDetail(id) { trace.push(['grass', id]); return true; } });
        assert.strictEqual((await env.run()).ranchGrass, 20, mode);
        assert.strictEqual(findCalls(env.calls, 'AddFeed').length, 2);
        await settleVisuals();
        const expected = mode.startsWith('poll') ? ['poll', ['grass', 8101]] :
            mode === 'fallback' ? [['detail', 0, 42], ['grass', 8101]] : [];
        assert.deepStrictEqual(trace, expected, mode);
        assert.strictEqual(env.api.__internals.state.consecutiveErrors, 0, mode);
        if (mode === 'poll-fail') assert.ok(env.logs.some(line => line.includes('已同步刷新游戏画面（加草机）')));
    }
});

test('Visual sync: no extra requests after a read-only round, rejected write or when disabled', async () => {
    for (const mode of ['read-only', 'rejected', 'disabled']) {
        const env = mode === 'disabled' ? harvestVisualScenario({ autoRefreshUi: false }) : scenario({
            AllLands: () => mode === 'read-only' ? emptyLands([1]) : new W().msg(1, buildLand(1, true, buildPlant(6), 1)).finish(),
            Harvest: () => ({ code: 7, body: EMPTY })
        }, { farm: { ...FARM_OFF, harvest: true } });
        const ui = exposeFarmVisuals(env);
        await env.run();
        await settleVisuals();
        assert.strictEqual(findCalls(env.calls, 'AllLands').length, 1);
        assert.strictEqual(findCalls(env.calls, 'Bag').length, 0);
        assert.deepStrictEqual(ui.trace, []);
        assert.deepStrictEqual(ui.events, []);
    }
});

test('Visual sync: throwing decoders and rejected native calls leave the round and breaker untouched', async () => {
    const env = harvestVisualScenario();
    const tried = [];
    const ui = exposeFarmVisuals(env, {
        landsReply: { decode() { tried.push('lands'); throw Error('decode'); } },
        items: { async updateItemInfo() { tried.push('bag'); throw Error('item'); } },
        tasks: { async requestTaskData() { tried.push('task'); throw Error('task'); } }
    });
    const summary = await env.run();
    assert.strictEqual(summary.harvested, 1);
    await settleVisuals();
    assert.deepStrictEqual(tried.sort(), ['bag', 'lands', 'task']);
    assert.deepStrictEqual(ui.events, []);
    assert.strictEqual(ui.state.consecutiveErrors, 0);
    assert.strictEqual(ui.state.tripped, false);
    assert.strictEqual(summary.errors, 0);
    assert.ok(!env.logs.some(line => line.includes('已同步刷新游戏画面（')));
});

test('Visual sync: dispatch failures are isolated; an unresolved refresh never holds the next round', async () => {
    const env = harvestVisualScenario();
    const attempted = [];
    const ui = exposeFarmVisuals(env, {
        model: { async setOperationLimits() { throw Error('limits'); } },
        message: { dispatchEvent(name) {
            attempted.push(name);
            if (name === 'LANDS_UPDATED') throw Error('dispatch');
        }},
        tasks: { requestTaskData: () => new Promise(() => {}) }
    });
    assert.strictEqual((await env.run()).harvested, 1);
    await settleVisuals();
    assert.deepStrictEqual(attempted, ['LANDS_UPDATED', 'FORCE_REFRESH_PLANT_DETAIL']);
    assert.strictEqual(ui.state.busy, false);
    assert.strictEqual(ui.state.tripped, false);
    assert.strictEqual(ui.state.consecutiveErrors, 0);
    assert.strictEqual((await env.run()).harvested, 0, 'a second round can start immediately');
});

test('Plant: 24 plots are encoded as distinct items, each with one packed land ID', async () => {
    const ids = Array.from({ length: 24 }, (_, i) => 121 + i);
    const env = scenario({
        AllLands: () => {
            const w = new W();
            ids.forEach(id => w.msg(1, buildLand(id, true, null, 1)));
            return w.finish();
        },
        Bag: () => bagReply([[20307, 24]]), GetBag: () => EMPTY, ShopProfiles: () => EMPTY,
        Plant: () => EMPTY
    }, { farm: { ...FARM_OFF, plant: true }, plantStrategy: 'fixed', seedId: 20307 });
    assert.strictEqual((await env.run()).planted, 24);
    const calls = findCalls(env.calls, 'Plant');
    assert.strictEqual(calls.length, 1);
    assert.deepStrictEqual(plantItems(calls[0]), ids.map(id => [20307, [id]]));
    for (const item of PBQ.subs(calls[0].m, 2)) assert.deepStrictEqual(item[2].map(e => e.w), [2]);
    assert.strictEqual(env.api.__internals.state.plantSingleMode, false);
});

const PLANT_REJECTED = { code: 1, message: '请求参数错误' };

test('Plant: rejected batch falls back to single plots and remembers the mode next cycle', async () => {
    const ids = Array.from({ length: 24 }, (_, i) => i + 1);
    const successful = [];
    const env = scenario({
        AllLands: () => emptyLands(ids.map(() => 1)),
        Bag: () => bagReply([[20307, 24]]), GetBag: () => EMPTY, ShopProfiles: () => EMPTY,
        Plant: call => {
            const items = plantItems(call);
            if (items.length > 1) return PLANT_REJECTED;
            successful.push(items[0][1][0]);
            return EMPTY;
        }
    }, { farm: { ...FARM_OFF, plant: true }, plantStrategy: 'fixed', seedId: 20307 });
    const state = env.api.__internals.state;
    assert.strictEqual(state.plantSingleMode, false);
    assert.strictEqual((await env.run()).planted, 24);
    assert.deepStrictEqual(findCalls(env.calls, 'Plant').map(c => plantItems(c).length), [24, ...ids.map(() => 1)]);
    assert.deepStrictEqual(successful, ids);
    assert.strictEqual(state.plantSingleMode, true);
    assert.strictEqual(state.tripped, false);
    assert.strictEqual(state.consecutiveErrors, 0);

    env.calls.length = 0;
    successful.length = 0;
    assert.strictEqual((await env.run()).planted, 24);
    assert.deepStrictEqual(findCalls(env.calls, 'Plant').map(plantItems), ids.map(id => [[20307, [id]]]));
    assert.deepStrictEqual(successful, ids);
    assert.strictEqual(state.tripped, false);
});

test('Plant: a mid-run business rejection leaves only that exact plot for another seed', async () => {
    const env = scenario({
        AllLands: () => emptyLands([1, 1, 1]),
        Bag: () => bagReply([[20108, 3], [20307, 1]]), GetBag: () => EMPTY, ShopProfiles: () => EMPTY,
        Plant: call => {
            const items = plantItems(call);
            if (items.length > 1 || (items[0][0] === 20108 && items[0][1][0] === 2)) return PLANT_REJECTED;
            return EMPTY;
        }
    }, { farm: { ...FARM_OFF, plant: true } });
    exposeTables(env, { ItemInfo: { configs: { 20108: { type: 5 }, 20307: { type: 5 } } } });
    assert.strictEqual((await env.run()).planted, 3);
    assert.deepStrictEqual(findCalls(env.calls, 'Plant').map(plantItems), [
        [[20108, [1]], [20108, [2]], [20108, [3]]],
        [[20108, [1]]], [[20108, [2]]], [[20108, [3]]], [[20307, [2]]]
    ]);
    const state = env.api.__internals.state;
    assert.strictEqual(state.plantSingleMode, true);
    assert.strictEqual(state.consecutiveErrors, 0);
    assert.strictEqual(state.tripped, false);
});

test('Plant: batch, probe, and mid-run timeouts still count toward the breaker', async () => {
    for (const timeoutAt of [1, 2, 3]) {
        let attempts = 0;
        const env = scenario({
            AllLands: () => emptyLands([1, 1, 1]),
            Bag: () => bagReply([[20307, 3]]), GetBag: () => EMPTY, ShopProfiles: () => EMPTY,
            Plant: () => {
                attempts++;
                if (attempts === timeoutAt) return null; // No RPC callback.
                return attempts === 1 ? PLANT_REJECTED : EMPTY;
            }
        }, { farm: { ...FARM_OFF, plant: true }, plantStrategy: 'fixed', seedId: 20307 });
        assert.strictEqual((await env.run()).planted, timeoutAt === 3 ? 1 : 0);
        assert.strictEqual(attempts, timeoutAt, 'do not retry a transport failure as a business rejection');
        const state = env.api.__internals.state;
        assert.strictEqual(state.plantSingleMode, timeoutAt === 3);
        assert.strictEqual(state.consecutiveErrors, 1);
        assert.strictEqual(state.tripped, true);
        assert.ok(env.api.getDiagnostics().logs.some(l => l.level === 'warn' && l.msg.includes('请求超时')));
    }
});

test('Bag + GetBag merge: event seeds in physical and virtual tabs fill plots in separate batches', async () => {
    const env = scenario({
        AllLands: () => emptyLands([1, 1, 1, 2, 2]),
        Bag: () => bagReply([[701, 2], [990, 50]]),
        GetBag: () => new W().msg(1, buildItem(701, 3)).msg(1, buildItem(703, 5))
            .msg(1, buildItem(704, 5)).msg(2, buildItem(702, 2)).msg(2, buildItem(701, 1)).finish(),
        ShopProfiles: () => new W().msg(1, profile(11, 2)).finish(),
        ShopInfo: () => new W().msg(1, shopGoods(1, 800, 10)).finish(),
        Plant: () => EMPTY
    }, { farm: { ...FARM_OFF, plant: true } });
    exposeTables(env, {
        ItemInfo: { configs: { 701: { name: 'event', type: 5 }, 990: { type: 4 }, 704: { type: 5 } } },
        Plant: { getAllConfigs: () => new Map([
            [1, { seedId: 702, grow_phases: '1:43200;2:43200', land_level_need: 2 }],
            [2, { seed_id: 703, grow_phases: '1:86400', size: 2 }],
            [3, { seed_id: 704, grow_phases: '1:86400', land_level_need: 3 }]
        ]) }
    });
    const summary = await env.run();
    assert.strictEqual(summary.planted, 5);
    assert.deepStrictEqual(findCalls(env.calls, 'Plant').map(plantItems), [
        [[702, [4]], [702, [5]]], [[701, [1]], [701, [2]], [701, [3]]]
    ]);
    const bag = findCalls(env.calls, 'GetBag')[0];
    assert.strictEqual(bag.service, 'gamepb.itempb.ItemService');
    assert.deepStrictEqual([PBQ.num(bag.m, 1), PBQ.num(bag.m, 2)], [1, 0]);
    assert.strictEqual(findCalls(env.calls, 'BuyGoods').length, 0);
});

test('Seed shop: selects highest-priced in-stock unlocked 24h seed, including after using owned stock', async () => {
    for (const [owned, strategy] of [[0, 'bag'], [1, 'bag'], [1, 'buy']]) {
        const env = scenario({
            AllLands: () => emptyLands([1, 1, 1, 1]), Bag: () => bagReply(owned ? [[712, owned]] : []),
            GetBag: () => ({ code: 500, message: 'optional endpoint unavailable' }),
            ShopProfiles: () => new W().msg(1, profile(11, 2)).finish(),
            ShopInfo: () => new W().msg(1, shopGoods(1, 711, 40)).msg(1, shopGoods(2, 712, 80, { limit: 4, bought: 1 }))
                .msg(1, shopGoods(3, 713, 90, { unlocked: false })).msg(1, shopGoods(4, 714, 200))
                .msg(1, shopGoods(5, 715, 120, { limit: 1, bought: 1 })).msg(1, shopGoods(6, 716, 300)).finish(),
            BuyGoods: () => EMPTY, Plant: () => EMPTY
        }, { farm: { ...FARM_OFF, plant: true }, plantStrategy: strategy });
        exposeTables(env, { Plant: { _configs: [711, 712, 713, 714, 715, 716].map(id => ({
            id: id + 100, seed_id: id, grow_phases: id === 714 ? '1:1800' : '1:28800;2:57600;', size: id === 716 ? 2 : 1
        })) } });
        const summary = await env.run();
        const [buy] = findCalls(env.calls, 'BuyGoods');
        assert.deepStrictEqual([PBQ.num(buy.m, 1), PBQ.num(buy.m, 2), PBQ.num(buy.m, 3)], [2, 3, 80]);
        assert.strictEqual(buy.m[4], undefined, 'farm BuyGoods must omit auto_add');
        const useBag = owned && strategy === 'bag';
        assert.deepStrictEqual(findCalls(env.calls, 'Plant').map(plantItems),
            useBag ? [[[712, [1]]], [[712, [2]], [712, [3]], [712, [4]]]] : [[[712, [1]], [712, [2]], [712, [3]]]]);
        assert.strictEqual(summary.planted, useBag ? 4 : 3);
        assert.strictEqual(env.api.__internals.state.tripped, false);
    }
});

test('Seed shop fallback: closest known duration wins; without Plant data highest price wins', async () => {
    for (const expected of [2, 4]) {
        const env = scenario({
            AllLands: () => emptyLands([1]), Bag: () => EMPTY, GetBag: () => EMPTY,
            ShopProfiles: () => new W().msg(1, profile(11, 2)).finish(),
            ShopInfo: () => new W().msg(1, shopGoods(1, 741, 4)).msg(1, shopGoods(2, 742, 9))
                .msg(1, shopGoods(3, 743, 2)).msg(1, shopGoods(4, 744, 20)).finish(),
            BuyGoods: () => EMPTY, Plant: () => EMPTY
        }, { farm: { ...FARM_OFF, plant: true } });
        if (expected === 2) exposeTables(env, { Plant: { configs: [81000, 91800, 80000, 20000]
            .map((seconds, i) => ({ seed_id: 741 + i, grow_phases: '1:' + seconds })) } });
        assert.strictEqual((await env.run()).planted, 1);
        assert.strictEqual(PBQ.num(findCalls(env.calls, 'BuyGoods')[0].m, 1), expected);
    }
});

test('Fixed seed strategy uses the specified bag seed or buys that seed if missing', async () => {
    for (const count of [0, 1]) {
        const env = scenario({
            AllLands: () => emptyLands([1, 1]), Bag: () => bagReply([[741, count], [742, 10]]), GetBag: () => EMPTY,
            ShopProfiles: () => new W().msg(1, profile(11, 2)).finish(),
            ShopInfo: () => new W().msg(1, shopGoods(1, 741, 4)).msg(1, shopGoods(2, 742, 20)).finish(),
            BuyGoods: () => EMPTY, Plant: () => EMPTY
        }, { farm: { ...FARM_OFF, plant: true }, plantStrategy: 'fixed', seedId: 741 });
        assert.strictEqual((await env.run()).planted, count || 2);
        assert.deepStrictEqual(findCalls(env.calls, 'Plant').map(plantItems), [count ? [[741, [1]]] : [[741, [1]], [741, [2]]]]);
        assert.deepStrictEqual(findCalls(env.calls, 'BuyGoods').map(c => PBQ.num(c.m, 1)), count ? [] : [1]);
    }
});

function mallProduct(id, slot, free = true, available = true, ad = false, owned = false) {
    return new W().int(1, id).str(2, 'gift').int(3, slot).bool(6, free).bool(8, available)
        .int(17, ad ? 900 : 0).bool(18, ad).bool(20, owned);
}
test('Mall welfare: strict free filter, correct slot/scene pairs and nonfatal optional failure', async () => {
    const env = scenario({
        GetMallListBySlotType: ({ m }) => {
            const slot = PBQ.num(m, 1);
            if (slot === 5) return { code: 404, message: 'slot closed' };
            if (slot === 6) return new W().msg(1, mallProduct(41, slot)).msg(1, mallProduct(46, slot))
                .msg(1, mallProduct(47, slot)).finish();
            return new W().msg(1, mallProduct(41, slot)).msg(1, mallProduct(42, slot, false))
                .msg(1, mallProduct(43, slot, true, false)).msg(1, mallProduct(44, slot, true, true, true))
                .msg(1, mallProduct(45, slot, true, true, false, true)).int(2, 300).finish();
        },
        Purchase: ({ m }) => Uint8Array.of(8, PBQ.num(m, 1), 16, PBQ.num(m, 1) === 47 ? 0 : 1)
    }, { welfare: { ...WELFARE_OFF, mallDailyFree: true } });
    const summary = await env.run();
    assert.strictEqual(summary.mallFree, 2);
    assert.deepStrictEqual(findCalls(env.calls, 'GetMallListBySlotType').map(({ m }) => [PBQ.num(m, 1), PBQ.bool(m, 2), PBQ.num(m, 3)]),
        [[1, false, 1], [5, false, 1], [6, false, 2]]);
    assert.deepStrictEqual(findCalls(env.calls, 'Purchase').map(({ m }) => [PBQ.num(m, 1), PBQ.num(m, 2)]), [[41, 1], [46, 1], [47, 1]]);
    assert.ok(env.calls.every(c => c.service === 'gamepb.mallpb.MallService'));
    assert.strictEqual(env.api.__internals.state.tripped, false);
});

test('Daily first share: checks, reports, claims, then skips the same local day', async () => {
    const env = scenario({
        CheckCanShare: () => new W().bool(1, true).finish(), ReportShare: () => EMPTY,
        ClaimShareReward: () => new W().msg(1, buildItem(100, 1)).finish()
    }, { welfare: { ...WELFARE_OFF, dailyShare: true } });
    assert.strictEqual((await env.run()).shareClaimed, 1);
    assert.strictEqual((await env.run()).shareClaimed, 0);
    assert.deepStrictEqual(env.calls.map(c => c.method), ['CheckCanShare', 'ReportShare', 'ClaimShareReward']);
    assert.ok(env.calls.every(c => c.service === 'gamepb.sharepb.ShareService'));
    const [check, report, claim] = env.calls.map(c => c.m);
    assert.deepStrictEqual(check, {});
    assert.deepStrictEqual([PBQ.num(report, 1), PBQ.ints(report, 2), PBQ.num(report, 3), PBQ.num(report, 4)], [1, [], 0, 0]);
    assert.strictEqual(report[4], undefined, 'no ShareDoc leaves doc_id at its protobuf default');
    assert.strictEqual(PBQ.num(claim, 1), 1);
});

test('Daily first share: report uses the first positive, non-abandoned ShareDoc ID', async () => {
    const env = scenario({
        CheckCanShare: () => new W().bool(1, true).finish(), ReportShare: () => EMPTY,
        ClaimShareReward: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, dailyShare: true } });
    exposeTables(env, { ShareDoc: { getAllConfigs: () => new Map([
        [1, { id: '10', abandon: '1' }], [2, { id: 0, abandon: 0 }],
        [3, { id: '145', abandon: '0' }], [4, { id: 146, abandon: 0 }]
    ]) } });
    assert.strictEqual((await env.run()).shareClaimed, 1);
    const [report] = findCalls(env.calls, 'ReportShare');
    assert.deepStrictEqual(report.m[4], [{ w: 0, v: 145 }]);
    assert.strictEqual(PBQ.num(report.m, 1), 1);
});

test('Daily first share: server or selfModel can indicate the reward is already claimed', async () => {
    for (const useModel of [false, true]) {
        const env = scenario({ CheckCanShare: () => EMPTY }, { welfare: { ...WELFARE_OFF, dailyShare: true } });
        if (useModel) defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/GlobalData.ts', exportFn => {
            exportFn('GlobalData', { selfModel: { shareInfos: { 1: { is_claimed: true } } } });
        });
        assert.strictEqual((await env.run()).shareClaimed, 0);
        assert.strictEqual((await env.run()).shareClaimed, 0);
        assert.deepStrictEqual(env.calls.map(c => c.method), useModel ? [] : ['CheckCanShare']);
    }
});

function goodsCard(id, purchased = false) {
    return new W().int(1, id).int(2, 309).int(3, 1).int(4, 3).int(5, 1).int(6, 100).int(7, 50)
        .bool(8, purchased).int(9, 200);
}
test('Mystery shop: buys each unpurchased card and continues after an insufficient balance error', async () => {
    const env = scenario({
        GetActiveNPC: () => new W().bool(1, true).msg(2, goodsCard(50, true)).msg(2, goodsCard(0)).msg(2, goodsCard(51))
            .msg(2, goodsCard(52)).msg(2, goodsCard(53)).int(3, 100).int(4, 200).finish(),
        Buy: ({ m }) => {
            const id = PBQ.num(m, 1);
            if (id === 51) return { code: 401, message: 'insufficient balance' };
            return new W().msg(1, buildItem(309, 3)).msg(2, goodsCard(id, true)).finish();
        }
    }, { welfare: { ...WELFARE_OFF, mysteryShop: true } });
    assert.strictEqual((await env.run()).mysteryBought, 2);
    assert.deepStrictEqual(findCalls(env.calls, 'Buy').map(c => PBQ.num(c.m, 1)), [51, 52, 53]);
    assert.ok(env.calls.every(c => c.service === 'gamepb.mysteryshoppb.MysteryShopService'));
    assert.strictEqual(env.api.__internals.state.tripped, false);
});

const RARE_ONLY = { welfare: { ...WELFARE_OFF, rareShop: true } };
function rareShelf(...slots) {
    const reply = new W().int(1, 301);
    for (const [slot, left, currency, price, discount] of slots) {
        reply.msg(2, new W().int(1, slot).int(2, 20000 + slot).int(3, left).int(4, currency)
            .int(5, price).int(7, 999).str(8, discount));
    }
    return reply.finish();
}

test('Rare shop: default on, filters restricted currencies even at zero price and sends exact shelf fields', async () => {
    const { rareShop, ...legacy } = WELFARE_OFF;
    const env = scenario({
        RefreshShopInfo: () => rareShelf([1, 3, 1001, 25, '5折'], [2, 4, 1004, 1, '7.5折'],
            [3, 5, 1002, 2], [4, 0, 1001, 1], [5, 1, 0, 0], [6, 2, 0, 10],
            [7, 1, 1004, 0], [8, 1, 1002, 0], [130, 150, 1010, 2]),
        Bag: () => EMPTY, RefreshShopBuy: () => EMPTY
    }, { welfare: legacy });
    assert.strictEqual((await env.run()).rareShopBought, 154);
    const shop = env.calls.filter(c => c.method !== 'Bag');
    assert.ok(shop.every(c => c.service === 'gamepb.shoppb.ShopService'));
    assert.deepStrictEqual(shop.map(c => c.method), ['RefreshShopInfo', 'RefreshShopBuy', 'RefreshShopBuy', 'RefreshShopBuy']);
    assert.deepStrictEqual(shop.map(c => c.bytes), [[8, 8], ...[[1, 3], [5, 1], [130, 150]].map(([slot, count]) =>
        Array.from(new W().int(1, 8).int(2, 301).int(3, slot).int(4, count).finish()))]);
    assert.strictEqual(findCalls(env.calls, 'RefreshShopRefresh').length, 0);
    assert.match(env.api.__internals.state.lastSummary, /稀有商店154/);
});

test('Rare shop: gold budget clamps across slots and skips unaffordable items', async () => {
    const env = scenario({
        RefreshShopInfo: () => rareShelf([1, 2, 1001, 10], [2, 8, 1001, 5], [3, 1, 1001, 3]),
        Bag: () => bagReply([[1001, 32]]), RefreshShopBuy: () => EMPTY
    }, RARE_ONLY);
    assert.strictEqual((await env.run()).rareShopBought, 4);
    assert.deepStrictEqual(findCalls(env.calls, 'RefreshShopBuy').map(c => [PBQ.num(c.m, 3), PBQ.num(c.m, 4)]), [[1, 2], [2, 2]]);
    assert.ok(env.logs.some(line => line.includes('金币不足')));
});

test('Rare shop: disabled while other welfare runs', async () => {
    const env = scenario({ GetActiveNPC: () => EMPTY }, { welfare: { ...WELFARE_OFF, mysteryShop: true } });
    assert.strictEqual((await env.run()).rareShopBought, 0);
    assert.deepStrictEqual(env.calls.map(c => c.method), ['GetActiveNPC']);
});

test('Rare shop: failed buys preserve budget and do not trip the circuit', async () => {
    const env = scenario({
        RefreshShopInfo: () => rareShelf([1, 2, 1001, 10], [2, 2, 1001, 10]),
        Bag: () => bagReply([[1001, 20]]),
        RefreshShopBuy: ({m}) => PBQ.num(m, 3) === 1 ? { code: 401, message: 'RefreshShopSoldOut' } : EMPTY
    }, RARE_ONLY);
    const summary = await env.run();
    assert.deepStrictEqual([summary.rareShopBought, summary.errors], [2, 0]);
    assert.strictEqual(findCalls(env.calls, 'RefreshShopBuy').length, 2);
    assert.strictEqual(env.api.__internals.state.tripped, false);
});

function ranchDetail(id, capacity, type, animals) {
    const w = new W().int(1, id).int(2, capacity).int(3, animals.length).int(6, type);
    animals.forEach((animal, i) => w.msg(4, buildAnimal(id, i, 1000 + i, animal.id, 5, { ...animal, canHarvest: animal.ready })));
    return w;
}
function placedItems(call) {
    return PBQ.subs(call.m, 1).map(p => {
        assert.strictEqual(PBQ.num(p, 3), 0, 'Dec-25 PlaceAnimalItem must leave tag 3 (giant_cub_item_id) at 0');
        return [PBQ.num(p, 1), PBQ.num(p, 2), PBQ.num(p, 4)];
    });
}

test('Plant: five unplantable owned seeds do not block alternate planting, ranch, or welfare', async () => {
    const rejected = [20108, 20193, 20251, 20307, 20516];
    const usable = 20601;
    for (const useOwned of [true, false]) {
        const owned = rejected.map(id => [id, 2]);
        if (useOwned) owned.push([usable, 2]);
        const errorCounts = [];
        const env = scenario({
            AllLands: () => emptyLands([1, 1]), Bag: () => bagReply(owned), GetBag: () => EMPTY,
            ShopProfiles: () => new W().msg(1, profile(11, 2)).finish(),
            ShopInfo: () => new W().msg(1, shopGoods(1, usable, useOwned ? 0 : 80)).finish(),
            BuyGoods: () => EMPTY,
            Plant: call => {
                errorCounts.push(env.api.__internals.state.consecutiveErrors);
                return rejected.includes(plantItems(call)[0][0]) ? PLANT_REJECTED : EMPTY;
            },
            GetRanchDetail: () => new W().msg(1, ranchDetail(9001, 2, 1, [])).finish(),
            GetMallListBySlotType: ({ m }) => PBQ.num(m, 1) === 1 ? new W().msg(1, mallProduct(41, 1)).finish() : EMPTY,
            Purchase: () => EMPTY,
            CheckCanShare: () => new W().bool(1, true).finish(), ReportShare: () => EMPTY, ClaimShareReward: () => EMPTY,
            GetActiveNPC: () => new W().bool(1, true).msg(2, goodsCard(52)).finish(), Buy: () => EMPTY
        }, {
            errorThreshold: 5, farm: { ...FARM_OFF, plant: true },
            ranch: { ...RANCH_OFF, enabled: true, harvest: true },
            welfare: { mallDailyFree: true, dailyShare: true, mysteryShop: true, rareShop: false }
        });
        exposeTables(env, { Plant: { configs: [...rejected, usable].map(seed_id => ({ seed_id, grow_phases: '1:86400' })) } });
        const summary = await env.run();
        assert.deepStrictEqual(findCalls(env.calls, 'Plant').map(plantItems), [
            ...rejected.flatMap(id => [[[id, [1]], [id, [2]]], [[id, [1]]]]), [[usable, [1]], [usable, [2]]]
        ]);
        assert.strictEqual(errorCounts.length, 11);
        assert.ok(errorCounts.every(n => n === 0));
        assert.deepStrictEqual(findCalls(env.calls, 'BuyGoods').map(c => PBQ.num(c.m, 2)), useOwned ? [] : [2]);
        assert.deepStrictEqual([summary.planted, summary.ranchRanches, summary.mallFree, summary.shareClaimed, summary.mysteryBought],
            [2, 1, 1, 1, 1]);
        const diag = env.api.getDiagnostics();
        assert.strictEqual(diag.tripped, false);
        assert.strictEqual(diag.consecutiveErrors, 0);
        assert.strictEqual(env.api.__internals.state.plantSingleMode, false, 'seed rejection is not evidence of single-only support');
        for (const id of rejected) {
            assert.ok(diag.logs.some(l => l.level === 'warn' && l.msg === `跳过不可种植种子 ${id}：请求参数错误`));
        }
    }
});

test('Ranch: refreshes after harvest; uses compatible giant from bag, then highest-priced compatible shop cub', async () => {
    let harvested = false;
    const env = scenario({
        GetRanchDetail: () => new W().msg(1, ranchDetail(9001, 2, 1, harvested ? [] : [{ id: 70, ready: true }, { id: 71, ready: true }]))
            .msg(1, ranchDetail(9002, 1, 9, [])).finish(),
        HarvestRanch: () => { harvested = true; return EMPTY; },
        Bag: () => bagReply([[810, 1], [811, 5]]),
        GetBag: () => new W().msg(1, buildItem(810, 1)).finish(),
        ShopProfiles: () => new W().msg(1, profile(400, 2)).msg(1, profile(501, 5)).finish(),
        ShopInfo: () => new W().msg(1, shopGoods(1, 812, 50)).msg(1, shopGoods(2, 813, 90))
            .msg(1, shopGoods(3, 811, 500)).msg(1, shopGoods(4, 814, 150, { unlocked: false }))
            .msg(1, shopGoods(5, 814, 200, { limit: 1, bought: 1 })).finish(),
        BuyGoods: () => EMPTY,
        PlaceAnimal: () => new W().msg(1, ranchDetail(9001, 2, 1, [{ id: 70 }, { id: 73 }])).finish()
    }, { ranch: { ...RANCH_OFF, enabled: true, harvest: true, place: true } });
    exposeTables(env, {
        MCAnimalConfig: { configs: [
            { id: 70, husbandry_type: 'coop', cub_item_id: 815 }, { id: 71, husbandry_type: 'shed', cub_item_id: 811 },
            { id: 72, husbandry_type: 1, cub_item_id: 812 }, { id: 73, husbandry_type: 'poultry', cub_item_id: 813 },
            { id: 74, husbandry_type: 'coop', cub_item_id: 814 }
        ] },
        MCAnimalMutation: { configs: [{ mutation_type: 1, animal_id: 70, giant_cub_item_id: 810 }] }
    });
    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/mcConfigEnumDef.ts', exportFn => {
        exportFn('mcHusbandryTypeStr', { 1: 'poultry', 2: 'barn' });
    });
    const summary = await env.run();
    assert.strictEqual(summary.ranchHarvested, 2);
    assert.strictEqual(summary.ranchPlaced, 2);
    assert.deepStrictEqual(env.calls.map(c => c.method), [
        'AllCells', 'GetRanchDetail', 'HarvestRanch', 'GetRanchDetail', 'Bag', 'GetBag', 'ShopProfiles', 'ShopInfo', 'BuyGoods', 'PlaceAnimal', 'GetRanchDetail'
    ]);
    assert.strictEqual(PBQ.num(findCalls(env.calls, 'GetRanchDetail')[1].m, 1), 0);
    assert.strictEqual(PBQ.num(findCalls(env.calls, 'GetBag')[0].m, 1), 2);
    assert.strictEqual(PBQ.num(findCalls(env.calls, 'ShopProfiles')[0].m, 1), 2);
    assert.strictEqual(PBQ.num(findCalls(env.calls, 'ShopInfo')[0].m, 1), 501);
    const [buy] = findCalls(env.calls, 'BuyGoods');
    assert.deepStrictEqual([PBQ.num(buy.m, 1), PBQ.num(buy.m, 2), PBQ.num(buy.m, 3)], [2, 1, 90]);
    assert.strictEqual(buy.m[4], undefined, 'ranch BuyGoods must not place cubs before PlaceAnimal');
    const [place] = findCalls(env.calls, 'PlaceAnimal');
    assert.strictEqual(place.service, 'gamepb.animalpb.AnimalService');
    assert.deepStrictEqual(placedItems(place), [[9001, 70, 810], [9001, 73, 0]]);
});

test('Ranch: placement runs without harvest and uses captured cub helper and existing animal type', async () => {
    const env = scenario({
        GetRanchDetail: () => new W().msg(1, ranchDetail(9001, 2, 0, [{ id: 70 }])).finish(),
        Bag: () => bagReply([[810, 1]]), GetBag: () => EMPTY,
        PlaceAnimal: () => new W().msg(3, new W().int(1, 9001)).finish()
    }, { ranch: { ...RANCH_OFF, enabled: true, place: true } });
    const animal = { id: 70, husbandry_type: 'custom' };
    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/MCAnimalConfigHelper.ts', exportFn => {
        exportFn('MCAnimalConfigHelper', {
            getAllAnimals: () => [animal],
            resolveCubItem: id => id === 810 ? { animal, animalId: 70, isGiant: false, giantCubItemId: 0 } : null
        });
    });
    assert.strictEqual((await env.run()).ranchPlaced, 1);
    assert.deepStrictEqual(env.calls.map(c => c.method), ['AllCells', 'GetRanchDetail', 'Bag', 'GetBag', 'PlaceAnimal', 'GetRanchDetail']);
    assert.deepStrictEqual(placedItems(findCalls(env.calls, 'PlaceAnimal')[0]), [[9001, 70, 0]]);
});

const TEST_NOW = 1730000000000;

function fakeClock(start = TEST_NOW) {
    let now = start;
    const intervals = [];
    const timeouts = new Map();
    let nextId = 1;
    return {
        sandbox: {
            Date: class extends Date { static now() { return now; } },
            Math: Object.assign(Object.create(Math), { random: () => 0.5 }),
            setTimeout: (fn, ms) => {
                const id = nextId++;
                timeouts.set(id, { fn, ms });
                if (ms === 0) queueMicrotask(() => { if (timeouts.delete(id)) fn(); });
                return id;
            },
            clearTimeout: id => timeouts.delete(id),
            setInterval: fn => intervals.push(fn)
        },
        now: () => now,
        advance: ms => { now += ms; },
        heartbeat: () => intervals.forEach(fn => fn()),
        timeouts
    };
}

function plantTimeline(entries) {
    const plant = new W().int(1, 5001).int(15, 86400);
    for (const [phase, begin, id, dry, weeds, insect] of entries) {
        plant.msg(4, new W().int(1, phase).int(2, begin).int(3, id).int(6, dry).int(7, weeds).int(8, insect));
    }
    return plant.finish();
}

function growingLand(at, now = TEST_NOW) {
    return new W().msg(1, buildLand(1, true, plantTimeline([[1, now - 1000], [6, at]]))).finish();
}

function snapshot(value) { return JSON.parse(JSON.stringify(value)); }

test('Smart decode: AllLands retains phases and selects the latest begun phase in seconds or ms', () => {
    const clock = fakeClock();
    const { DEC } = loadBot(clock.sandbox).api.__internals;
    for (const scale of [1, 1000]) {
        const entries = [[6, (TEST_NOW + 120000) / scale, 37], [3, (TEST_NOW - 1000) / scale, 16, 12, 34, 56],
            [1, (TEST_NOW - 100000) / scale, 1], [7, (TEST_NOW + 1000000) / scale, 0]];
        const decode = () => DEC.allLands(new W().msg(1, buildLand(1, true, plantTimeline(entries))).finish()).lands[0].plant;
        const plant = decode();
        assert.deepStrictEqual(snapshot(plant.phases[1]), { phase: 3, beginTime: entries[1][1], phaseId: 16,
            dryTime: 12, weedsTime: 34, insectTime: 56 });
        assert.deepStrictEqual(Array.from(plant.phases, p => p.phase), [6, 3, 1, 7]);
        assert.strictEqual(plant.phase, 3);
        assert.strictEqual(plant.matureAtMs, TEST_NOW + 120000);
        assert.strictEqual(plant.growSec, 86400);
        clock.advance(120000);
        assert.strictEqual(decode().phase, 6, 'a phase beginning exactly now is active');
        clock.advance(-120000);
    }
    const lands = new W().msg(1, buildLand(1, true, plantTimeline([[3, 0], [6, 0]])))
        .msg(1, buildLand(2, true, plantTimeline([[2, TEST_NOW + 3000], [6, TEST_NOW + 6000]])))
        .msg(1, buildLand(3, true, plantTimeline([[7, 0], [6, TEST_NOW + 2000]])));
    assert.deepStrictEqual(Array.from(DEC.allLands(lands.finish()).lands, l => [l.plant.phase, l.plant.matureAtMs]),
        [[3, 0], [2, TEST_NOW + 6000], [7, TEST_NOW + 2000]]);
});

test('Smart decode: ranch animal readiness timestamps preserve int64 milliseconds', () => {
    const { DEC } = loadBot().api.__internals;
    const expected = { growReadyAtMs: TEST_NOW + 2345, produceReadyAtMs: TEST_NOW + 3456,
        infantReadyAtMs: TEST_NOW + 1234, producing: true, canDeliver: true,
        deliveringUntilMs: TEST_NOW + 4567, matureReadyAtMs: TEST_NOW + 5678 };
    const ranch = ranchDetail(9001, 2, 1, [{ id: 70, ...expected }, { id: 70 }]);
    const [a, empty] = DEC.ranchDetail(new W().msg(1, ranch).finish()).ranches[0].animals;
    for (const [key, value] of Object.entries(expected)) {
        assert.strictEqual(a[key], value, key);
        assert.strictEqual(empty[key], typeof value === 'number' ? 0 : false, key);
    }
});

test('Smart harvest: earliest future farm or ranch timestamp and all three ranch reasons', () => {
    const { computeNextHarvest } = loadBot().api.__internals;
    const land = (phase, offset, unlocked = true) => ({ unlocked, plant: { id: 5001, phase, matureAtMs: TEST_NOW + offset } });
    const lands = [land(1, 10000), land(4, 7000), land(4, 100, false), land(6, 200), land(7, 300), land(5, 0)];
    const labels = { produceReadyAtMs: '牧场动物产出', deliveringUntilMs: '牧场交付完成', matureReadyAtMs: '牧场动物成熟' };
    for (const [key, label] of Object.entries(labels)) {
        const ranches = [{ animals: [{ produceReadyAtMs: TEST_NOW + 8000, deliveringUntilMs: TEST_NOW - 1 }] },
            { animals: [{ produceReadyAtMs: TEST_NOW, matureReadyAtMs: TEST_NOW + 20000, [key]: TEST_NOW + 4000 }] }];
        assert.deepStrictEqual(snapshot(computeNextHarvest(lands, ranches, TEST_NOW)), {
            nextHarvestAt: TEST_NOW + 4000, nextHarvestReason: label, farmNextAt: TEST_NOW + 7000, ranchNextAt: TEST_NOW + 4000
        });
    }
    assert.deepStrictEqual(snapshot(computeNextHarvest(lands, [{ animals: [{ matureReadyAtMs: TEST_NOW + 8000 }] }], TEST_NOW)), {
        nextHarvestAt: TEST_NOW + 7000, nextHarvestReason: '农场作物成熟', farmNextAt: TEST_NOW + 7000, ranchNextAt: TEST_NOW + 8000
    });
    assert.deepStrictEqual(snapshot(computeNextHarvest([], [], TEST_NOW)), {
        nextHarvestAt: 0, nextHarvestReason: '', farmNextAt: 0, ranchNextAt: 0
    });
});

test('Smart harvest: Plant.grow_phases estimates from the latest matched timestamp when phase 6 has no time', () => {
    const clock = fakeClock();
    const env = scenario({}, {}, clock.sandbox);
    exposeTables(env, { Plant: { configs: { 5001: { grow_phases: '种子:60;发芽:120;成熟:0' } } } });
    defineAndRun({ system: env.sandbox.System }, 'phase-types', exportFn => exportFn('confPhaseTypeStr', { 1: '种子', 8: '发芽' }));
    const { DEC, computeNextHarvest } = env.api.__internals;
    const lands = DEC.allLands(new W().msg(1, buildLand(1, true, plantTimeline([
        [1, (TEST_NOW - 80000) / 1000, 1], [3, TEST_NOW - 10000, 8], [6, 0]
    ]))).finish()).lands;
    assert.strictEqual(lands[0].plant.matureAtMs, 0);
    assert.strictEqual(computeNextHarvest(lands, [], TEST_NOW).farmNextAt, TEST_NOW + 110000);
    lands[0].plant.phases.forEach(p => { p.beginTime = 0; });
    assert.strictEqual(computeNextHarvest(lands, [], TEST_NOW).farmNextAt, 0);
});

test('Smart refresh: planting replaces an empty plot with its server maturity time', async () => {
    const clock = fakeClock();
    let planted = false;
    const due = TEST_NOW + 3600000;
    const env = scenario({
        AllLands: () => planted ? growingLand(due) : emptyLands([1]),
        Bag: () => bagReply([[20108, 1]]), GetBag: () => EMPTY,
        Plant: () => { planted = true; return EMPTY; }
    }, { farm: { ...FARM_OFF, plant: true, plantStrategy: 'fixed', seedId: 20108 } }, clock.sandbox);
    exposeTables(env, { Plant: { configs: [{ seed_id: 20108, grow_phases: '1:86400' }] } });
    assert.strictEqual((await env.api.runOnce('manual')).planted, 1);
    assert.strictEqual(findCalls(env.calls, 'AllLands').length, 2);
    assert.strictEqual(env.calls.at(-1).method, 'AllLands');
    assert.strictEqual(env.api.getDiagnostics().nextHarvestAt, due);
});

test('Smart refresh: harvesting updates ranch production, then placement supplies an earlier maturity', async () => {
    const clock = fakeClock();
    for (const place of [false, true]) {
        let harvested = false, placed = false;
        const produceDue = TEST_NOW + 180000;
        const matureDue = TEST_NOW + 90000;
        const env = scenario({
            GetRanchDetail: () => {
                const animals = [{ id: 70, ready: !harvested, produceReadyAtMs: harvested ? produceDue : TEST_NOW }];
                if (placed) animals.push({ id: 70, matureReadyAtMs: matureDue });
                return new W().msg(1, ranchDetail(9001, 2, 0, animals)).finish();
            },
            HarvestRanch: () => { harvested = true; return EMPTY; },
            Bag: () => bagReply([[810, 1]]), GetBag: () => EMPTY,
            PlaceAnimal: () => { placed = true; return new W().msg(3, new W().int(1, 9001)).finish(); }
        }, { ranch: { ...RANCH_OFF, enabled: true, harvest: true, place } }, clock.sandbox);
        const animal = { id: 70, husbandry_type: 'custom' };
        defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/MCAnimalConfigHelper.ts', exportFn => {
            exportFn('MCAnimalConfigHelper', {
                getAllAnimals: () => [animal],
                resolveCubItem: id => id === 810 ? { animal, animalId: 70, isGiant: false, giantCubItemId: 0 } : null
            });
        });
        const sm = await env.api.runOnce('overlay');
        assert.strictEqual(sm.ranchHarvested, 1);
        assert.strictEqual(sm.ranchPlaced, place ? 1 : 0);
        assert.strictEqual(findCalls(env.calls, 'GetRanchDetail').length, place ? 3 : 2);
        const d = env.api.getDiagnostics();
        assert.strictEqual(d.ranchNextAt, place ? matureDue : produceDue);
        assert.strictEqual(d.nextHarvestAt, d.ranchNextAt);
        assert.strictEqual(d.nextHarvestReason, place ? '牧场动物成熟' : '牧场动物产出');
    }
});

test('Harvest reminders: manual runs report farm and ranch targets with auto-loop off', async () => {
    const clock = fakeClock();
    const farmDue = TEST_NOW + 180000;
    const ranchDue = TEST_NOW + 90000;
    let hasHarvest = true;
    const env = scenario({
        AllLands: () => hasHarvest ? growingLand(farmDue) : emptyLands([1]),
        GetRanchDetail: () => new W().msg(1, ranchDetail(9001, 2, 0,
            hasHarvest ? [{ id: 70, produceReadyAtMs: ranchDue }] : [])).finish()
    }, {
        farm: { ...FARM_OFF, harvest: true },
        ranch: { ...RANCH_OFF, enabled: true, harvest: true }
    }, clock.sandbox);
    const { api, logs } = env;
    const events = () => logs.filter(l => l.startsWith(BRIDGE_TAG)).map(decodeBridgeLine);
    const verify = (reported, expected) => {
        for (const [key, value] of Object.entries(expected)) assert.strictEqual(reported[key], value, key);
        assert.strictEqual(reported.running, false);
        assert.strictEqual(reported.nextRunAt, 0);
    };
    assert.strictEqual(api.getDiagnostics().config.notifyOnHarvest, true);
    assert.strictEqual(api.getDiagnostics().harvestScheduleKnown, false);
    api.updateConfig({ notifyOnHarvest: false });
    api.updateConfig({ smartSchedule: false });
    assert.strictEqual(api.getDiagnostics().config.notifyOnHarvest, false);

    const expected = {
        nextHarvestAt: ranchDue, nextHarvestReason: '牧场动物产出',
        farmNextAt: farmDue, ranchNextAt: ranchDue, harvestScheduleKnown: true
    };
    await api.runOnce('manual');
    verify(api.getDiagnostics(), expected);
    verify(events().filter(e => e.type === 'status').at(-1), expected);
    api.pushDiag();
    const diag = events().filter(e => e.type === 'diag').at(-1).diag;
    verify(diag, expected);
    assert.strictEqual(diag.config.notifyOnHarvest, false);

    api.updateConfig({ notifyOnHarvest: true });
    assert.strictEqual(api.getDiagnostics().config.notifyOnHarvest, true);
    hasHarvest = false;
    await api.runOnce('manual');
    verify(events().filter(e => e.type === 'status').at(-1), {
        nextHarvestAt: 0, nextHarvestReason: '', farmNextAt: 0, ranchNextAt: 0, harvestScheduleKnown: true
    });
});

test('Smart schedule: buffertime, 15s minimum, logs, and periodic fallback', async () => {
    for (const [smart, offset, wait, label] of [
        [true, 60000, 70000, '农场作物成熟'], [true, 1000, 15000, '农场作物成熟'],
        [true, 0, 420000, '定期巡检'], [false, 60000, 420000, '定期巡检']
    ]) {
        const clock = fakeClock();
        const env = scenario({ AllLands: () => offset ? growingLand(TEST_NOW + offset) : emptyLands([1]) },
            { farm: { ...FARM_OFF, harvest: true } }, clock.sandbox);
        assert.strictEqual(env.api.getDiagnostics().smartSchedule, true, 'smart scheduling defaults on');
        env.api.updateConfig({ enabled: true, smartSchedule: smart, intervalMin: 7, jitterPct: 0 });
        assert.strictEqual(env.api.getDiagnostics().nextRunAt, TEST_NOW + 1500);
        assert.strictEqual(env.api.getDiagnostics().nextRunReason, '即将开始');
        await env.api.runOnce('manual');
        const diag = env.api.getDiagnostics();
        assert.strictEqual(diag.nextRunAt, TEST_NOW + wait);
        assert.strictEqual(diag.nextRunReason, label);
        assert.strictEqual(diag.smartSchedule, smart);
        assert.strictEqual(diag.farmNextAt, offset ? TEST_NOW + offset : 0);
        assert.strictEqual(diag.ranchNextAt, 0);
        const status = env.logs.filter(l => l.startsWith(BRIDGE_TAG)).map(decodeBridgeLine).filter(e => e.type === 'status').at(-1);
        for (const key of ['nextRunAt', 'nextRunReason', 'nextHarvestAt', 'nextHarvestReason', 'farmNextAt', 'ranchNextAt', 'smartSchedule']) {
            assert.strictEqual(status[key], diag[key], key);
        }
        const events = env.logs.filter(l => l.startsWith(BRIDGE_TAG)).map(decodeBridgeLine);
        assert.strictEqual(events.some(e => e.type === 'log' && JSON.stringify(e).includes('下次可收获：') &&
            JSON.stringify(e).includes(offset === 60000 ? '约 1分0秒后' : '约 1秒后')), !!offset);
    }
    const { formatRemain, formatClock } = loadBot().api.__internals;
    assert.strictEqual(formatRemain(90000000), '1天1小时');
    assert.strictEqual(formatRemain(3780000), '1小时3分');
    assert.strictEqual(formatRemain(62000), '1分2秒');
    assert.strictEqual(formatRemain(0), '0秒');
    assert.match(formatClock(TEST_NOW), /^\d{2}:\d{2}(:\d{2})?$/);
});

test('Smart schedule: manual runs replace an active due timer and toggling off restores periodic timing', async () => {
    const clock = fakeClock();
    let due = TEST_NOW + 3600000;
    const env = scenario({ AllLands: () => growingLand(due) }, { farm: { ...FARM_OFF, harvest: true } }, clock.sandbox);
    env.api.updateConfig({ enabled: true, intervalMin: 6, jitterPct: 0 });
    const { state } = env.api.__internals;
    await env.api.runOnce('alarm');
    const first = state.runTimer;
    assert.strictEqual(state.nextRunAt, due + 10000);
    clock.advance(1000);
    due = TEST_NOW + 180000;
    await env.api.runOnce('manual');
    assert.strictEqual(state.nextRunAt, due + 10000);
    assert.ok(!clock.timeouts.has(first));
    assert.strictEqual(clock.timeouts.get(state.runTimer).ms, due + 10000 - clock.now());
    env.api.updateConfig({ smartSchedule: false });
    assert.strictEqual(state.nextRunAt, clock.now() + 360000);
    assert.strictEqual(state.nextRunReason, '定期巡检');
    env.api.stopLoop();
    assert.strictEqual(state.nextRunAt, 0);
    assert.strictEqual(state.nextHarvestAt, due);
});

test('Smart recovery: offline alarms defer without errors, then heartbeat runs resume_due only once', async () => {
    const clock = fakeClock();
    const env = scenario({ AllLands: () => emptyLands([1]) }, { farm: { ...FARM_OFF, harvest: true } }, clock.sandbox);
    env.api.updateConfig({ enabled: true });
    const { state } = env.api.__internals;
    const nc = state.netControl;
    let online = false;
    nc.isNetWorking = () => online;
    assert.ok((await env.api.runOnce('alarm')).skipped);
    assert.strictEqual(state.pendingDueAt, TEST_NOW);
    assert.strictEqual(state.nextRunAt, 0);
    assert.strictEqual(state.consecutiveErrors, 0);
    assert.match(env.logs.join(' '), /游戏网络恢复后将自动补跑/);
    clock.heartbeat();
    assert.strictEqual(env.calls.length, 0);
    online = true;
    clock.heartbeat();
    assert.strictEqual(state.pendingDueAt, 0);
    clock.heartbeat();
    await new Promise(setImmediate);
    assert.strictEqual(env.calls.length, 1);
    assert.strictEqual(state.cycleCount, 1);
    const summary = env.logs.filter(l => l.startsWith(BRIDGE_TAG)).map(decodeBridgeLine).find(e => e.type === 'summary');
    assert.strictEqual(summary.summary.reason, 'resume_due');
    assert.ok(state.nextRunAt > TEST_NOW);
});

test('Smart recovery: alarm without a captured channel defers; automated sources honor the breaker', async () => {
    const clock = fakeClock();
    const { api } = loadBot(clock.sandbox);
    const { state } = api.__internals;
    api.startLoop();
    assert.strictEqual((await api.runOnce('alarm')).skipped, true);
    assert.strictEqual(state.pendingDueAt, TEST_NOW);
    api.stopLoop();
    assert.strictEqual(state.pendingDueAt, 0);
    state.tripped = true;
    for (const reason of ['auto', 'alarm', 'resume_due']) {
        assert.strictEqual((await api.runOnce(reason)).skipped, true);
        assert.strictEqual(state.tripped, true);
        assert.strictEqual(state.pendingDueAt, 0);
    }
    await api.runOnce('manual');
    assert.strictEqual(state.tripped, false);
});

test('Smart recovery: heartbeat catches a JS timer stalled beyond its due time', async () => {
    const clock = fakeClock();
    const env = scenario({ AllLands: () => emptyLands([1]) }, { farm: { ...FARM_OFF, harvest: true } }, clock.sandbox);
    env.api.updateConfig({ enabled: true });
    const { state } = env.api.__internals;
    const timer = state.runTimer;
    clock.advance(3499);
    clock.heartbeat();
    assert.strictEqual(env.calls.length, 0);
    clock.advance(1);
    clock.heartbeat();
    await new Promise(setImmediate);
    assert.strictEqual(state.cycleCount, 1);
    assert.strictEqual(env.calls.length, 1);
    assert.ok(!clock.timeouts.has(timer));
    assert.ok(state.nextRunAt > clock.now());
});

test('Smart schedule: long JS timers are chunked and do not harvest early', async () => {
    const clock = fakeClock();
    const due = TEST_NOW + 30 * 86400000;
    const env = scenario({ AllLands: () => growingLand(due), Harvest: () => EMPTY },
        { farm: { ...FARM_OFF, harvest: true } }, clock.sandbox);
    env.api.updateConfig({ enabled: true });
    await env.api.runOnce('manual');
    const { state } = env.api.__internals;
    const first = clock.timeouts.get(state.runTimer);
    const target = due + 10000;
    assert.strictEqual(state.nextRunAt, target);
    assert.strictEqual(first.ms, 2147483647);
    clock.advance(first.ms);
    first.fn();
    assert.strictEqual(state.cycleCount, 1);
    assert.strictEqual(state.nextRunAt, target);
    const second = clock.timeouts.get(state.runTimer);
    assert.strictEqual(second.ms, target - clock.now());
    clock.advance(second.ms);
    second.fn();
    await new Promise(setImmediate);
    assert.strictEqual(state.cycleCount, 2);
    assert.strictEqual(findCalls(env.calls, 'Harvest').length, 1);
});

const MAIL_ONLY = { welfare: { ...WELFARE_OFF, claimMail: true } };
const FRIEND_ONLY = { friend: { steal: true } };
const denied108 = () => ({ code: 403, body: EMPTY, message: 'limit' });
function preview108(id, reward = true, read = false) { return new W().str(1, id).bool(4, read).bool(5, reward); }
function inbox108() {
    return new W().msg(1, preview108('a')).msg(1, preview108('b')).msg(1, preview108('none', false))
        .msg(1, preview108('claimed', true, true)).finish();
}
function bagSpy108(env) {
    const state = env.api.__internals.state;
    state.itemManager = { ins: { updateItemInfo() {} } };
    state.gamepb.itempb.BagReply = { decode: () => ({}) };
}

test('邮件：跨场景去重，仅批量领取有奖邮件，刷新背包且绝不删除', async () => {
    const env = scenario({ GetEmailList: inbox108, BatchClaimEmail: () => new W().msg(1, buildItem(1, 2)).finish(), Bag: () => bagReply([[1, 2]]) }, MAIL_ONLY);
    bagSpy108(env);
    assert.strictEqual((await env.run()).mailClaimed, 2);
    await new Promise(setImmediate);
    assert.deepStrictEqual(findCalls(env.calls, 'GetEmailList').map(({m}) => [PBQ.num(m, 1), PBQ.num(m, 2)]), [[1,1],[2,1],[1,2],[2,2]]);
    const claims = findCalls(env.calls, 'BatchClaimEmail');
    assert.strictEqual(claims.length, 1);
    assert.strictEqual(claims[0].service, 'gamepb.emailpb.EmailService');
    assert.deepStrictEqual(claims[0].m[2].map(e => Buffer.from(e.v).toString()), ['a','b']);
    assert.strictEqual(findCalls(env.calls, 'Bag').length, 1);
    assert.ok(!env.calls.some(c => /Delete|^ClaimEmail$/.test(c.method)));
});

test('邮件：批量部分成功或拒单只重试待领取原始 ID，单封拒单不熔断', async () => {
    for (const fail of [false, true]) {
        const env = scenario({
            GetEmailList: ({m}) => PBQ.num(m, 1) === 2 && PBQ.num(m, 2) === 2 ? inbox108() : EMPTY,
            BatchClaimEmail: () => fail ? denied108() : new W().msg(1, buildItem(1,1)).str(2,'b').str(2,'foreign').finish(),
            ClaimEmail: ({m}) => PBQ.str(m, 2) === 'b' ? denied108() : new W().msg(1, buildItem(1,1)).finish()
        }, MAIL_ONLY);
        assert.strictEqual((await env.run()).mailClaimed, 1);
        const calls = findCalls(env.calls, 'ClaimEmail');
        assert.deepStrictEqual(calls.map(c => PBQ.str(c.m, 2)), fail ? ['a','b'] : ['b']);
        assert.ok(calls.every(c => PBQ.num(c.m,1) === 2 && PBQ.num(c.m,3) === 2));
        assert.strictEqual(env.api.__internals.state.tripped, false);
    }
});

test('邮件：只有已读带奖邮件时不批领、不单领、不删除', async () => {
    const env = scenario({ GetEmailList: () => new W().msg(1, preview108('old', true, true)).finish() }, MAIL_ONLY);
    assert.strictEqual((await env.run()).mailClaimed, 0);
    assert.deepStrictEqual(env.calls.map(c => c.method), Array(4).fill('GetEmailList'));
});

test('邮件：无奖或查询失败不领取、不熔断', async () => {
    const env = scenario({ GetEmailList: ({m}) => PBQ.num(m,1) === 1 ? denied108() : new W().msg(1,preview108('x',false)).finish() }, MAIL_ONLY);
    assert.strictEqual((await env.run()).mailClaimed, 0);
    assert.deepStrictEqual(env.calls.map(c => c.method), Array(4).fill('GetEmailList'));
    assert.strictEqual(env.api.__internals.state.tripped, false);
});

test('好友：默认关闭时零好友与访问请求', async () => {
    const env = scenario({});
    const state = env.api.__internals.state;
    state.hostGid = HOST_GID;
    assert.strictEqual(state.cfg.friend.steal, false);
    await env.run();
    assert.deepStrictEqual(env.calls, []);
});

function friend108(gid, farm, ranch, banned = false) {
    return new W().int(1,gid).int(11,3).bool(15,banned).msg(9,new W().int(6,farm)).msg(23,new W().int(4,ranch));
}
function friends108() {
    return new W().msg(1,friend108(HOST_GID,1,1)).msg(1,friend108(OTHER_GID+2,1,1,true))
        .msg(1,friend108(OTHER_GID+3,0,0)).msg(1,friend108(OTHER_GID,1,0)).msg(1,friend108(OTHER_GID+1,0,1)).finish();
}
function enter108() {
    const land = (id, flag, left, who) => buildLand(id,true,new W().int(1,88).bool(16,flag).int(18,left).int(14,who).finish());
    return new W().msg(2,land(7,true,1,OTHER_GID)).msg(2,land(8,true,1,HOST_GID))
        .msg(2,land(9,false,1)).msg(2,land(10,true,0)).finish();
}
function detail108() {
    const ranch = new W().int(1,99).msg(7,new W().int(1,1).int(3,2).bool(5,true))
        .msg(7,new W().int(1,2).bool(5,true)).msg(7,new W().int(1,3).int(3,1));
    return new W().msg(1,ranch).finish();
}
const friendHandlers108 = {
    GetAll: friends108, Enter: enter108, Leave: () => EMPTY, EnterHomestead: () => EMPTY,
    GetRanchDetail: detail108, LeaveHomestead: () => EMPTY,
    Harvest: () => new W().msg(2,buildItem(5,2)).finish(),
    StealProduce: () => new W().msg(4,new W().int(1,99).msg(10,buildItem(6,2))).finish()
};

function qqFriends108(env, plat, cache = []) {
    const sys = { system: env.sandbox.System };
    defineAndRun(sys, 'chunks:///_virtual/GlobalData.ts', exp => exp('GlobalData', { selfModel: { gid: HOST_GID, openId: 'me' } }));
    defineAndRun(sys, 'chunks:///_virtual/FriendManager.ts', exp => exp('FriendManager', { ins: { clientFriendList: cache } }));
    env.api.__internals.state.oops.plat = plat;
    env.api.__internals.state.latestRanches = [{ ranchInstId: 123 }];
}

test('好友：QQ 存储去重排除自己，SyncAll 双场景按字段 1 收取', async () => {
    const env = scenario({ ...friendHandlers108, SyncAll: friends108, Bag: () => bagReply([[1,2]]) }, FRIEND_ONLY);
    const ids = Array.from({ length: 1001 }, (_, i) => 'open' + i);
    qqFriends108(env, { getPlatName: () => 'qq', getFriendStorage: async () =>
        ['me', '', ...ids, ids[0]].map(openid => ({ openid })) }, [{ openid: 'stale' }]);
    bagSpy108(env);
    const summary = await env.run();
    assert.deepStrictEqual([summary.friendHarvested, summary.friendRanchStolen], [1,1]);
    assert.strictEqual(findCalls(env.calls, 'GetAll').length, 0);
    const sync = findCalls(env.calls, 'SyncAll');
    assert.deepStrictEqual(sync.map(c => PBQ.num(c.m,3)), [1,2]);
    for (const {service, m} of sync) {
        assert.strictEqual(service, 'gamepb.friendpb.FriendService');
        assert.strictEqual(m[1], undefined);
        assert.deepStrictEqual(m[2].map(e => Buffer.from(e.v).toString()), ids);
    }
    assert.deepStrictEqual(findCalls(env.calls,'Harvest').map(c => PBQ.num(c.m,2)), [OTHER_GID]);
    assert.deepStrictEqual(findCalls(env.calls,'StealProduce').map(c => PBQ.num(c.m,1)), [OTHER_GID+1]);
});

test('好友：存储失败后用缓存 openid 同步，空列表仍走 QQ SyncAll', async () => {
    for (const ids of [[], ['cached']]) {
        const env = scenario({ SyncAll: () => EMPTY }, FRIEND_ONLY);
        qqFriends108(env, { getPlatName: () => 'qq', getFriendStorage: async () => { throw Error('offline'); } },
            ['me', ...ids, ...ids].map(openid => ({openid})));
        await env.run();
        assert.deepStrictEqual(env.calls.map(c => c.method), ['SyncAll','SyncAll']);
        for (const {m} of env.calls) assert.deepStrictEqual((m[2] || []).map(e => Buffer.from(e.v).toString()), ids);
    }
});

test('好友：QQ 无标识且服务端无列表时只读缓存补齐双场景', async () => {
    const env = scenario({ ...friendHandlers108, SyncAll: () => EMPTY, Bag: () => bagReply([[1,2]]) }, FRIEND_ONLY);
    const cache = [{ gid: OTHER_GID, host_type: 3, plant: { steal_plant_num: 1 } },
        { gid: OTHER_GID+1, host_type: 3, big_farm_status: { steal_lot_count: 1 } }];
    const before = JSON.stringify(cache);
    qqFriends108(env, { getPlatName: () => 'qq' }, cache);
    bagSpy108(env);
    const summary = await env.run();
    assert.deepStrictEqual([summary.friendHarvested, summary.friendRanchStolen], [1,1]);
    assert.strictEqual(JSON.stringify(cache), before);
    assert.strictEqual(findCalls(env.calls, 'SyncAll').length, 2);
});

test('好友：非 QQ GetAll 参数错误仅警告不熔断', async () => {
    const env = scenario({ GetAll: () => ({code: 400, body: EMPTY, message: '请求参数错误'}) }, FRIEND_ONLY);
    env.api.__internals.state.hostGid = HOST_GID;
    assert.strictEqual((await env.run()).errors, 0);
    assert.strictEqual(env.calls[0].method, 'GetAll');
    assert.strictEqual(env.api.__internals.state.tripped, false);
});

test('好友：精准过滤并按场景访问，保留自家 GID、土地及到期时间，只刷新背包', async () => {
    const due = TEST_NOW + 3600000;
    const env = scenario({ ...friendHandlers108, AllLands: () => growingLand(due), Bag: () => bagReply([[1,2]]) },
        { ...FRIEND_ONLY, farm: { ...FARM_OFF, harvest: true } }, fakeClock().sandbox);
    const state = env.api.__internals.state;
    state.hostGid = HOST_GID;
    bagSpy108(env);
    const summary = await env.run();
    await new Promise(setImmediate);
    assert.deepStrictEqual([summary.friendHarvested, summary.friendRanchStolen], [1,1]);
    assert.deepStrictEqual(env.calls.map(c => c.method), ['AllLands','GetAll','Enter','Harvest','Leave','GetAll','EnterHomestead','GetRanchDetail','StealProduce','LeaveHomestead','Bag']);
    const [,farm,enter,harvest,leave,ranch,home,detail,steal,exit] = env.calls;
    const nums = (call,...fields) => fields.map(f => PBQ.num(call.m,f));
    assert.deepStrictEqual([PBQ.num(farm.m,1), PBQ.num(ranch.m,1)], [1,2]);
    assert.strictEqual(farm.service,'gamepb.friendpb.FriendService');
    assert.ok([enter,leave,home,exit].every(c => c.service === 'gamepb.visitpb.VisitService'));
    assert.deepStrictEqual(nums(enter,1,2,3),[OTHER_GID,2,3]);
    assert.deepStrictEqual(nums(leave,1,2),[OTHER_GID,3]);
    assert.deepStrictEqual(PBQ.ints(harvest.m,1),[7]);
    assert.deepStrictEqual(nums(harvest,2,3,4,5),[OTHER_GID,0,3,2]);
    assert.deepStrictEqual(nums(home,1,2,3),[OTHER_GID+1,2,3]);
    assert.deepStrictEqual(nums(exit,1,2),[OTHER_GID+1,3]);
    assert.strictEqual(PBQ.num(detail.m,1),OTHER_GID+1);
    assert.deepStrictEqual(PBQ.ints(detail.m,2),[]);
    assert.strictEqual(PBQ.num(steal.m,1),OTHER_GID+1);
    assert.deepStrictEqual(PBQ.subs(steal.m,2).map(m => [PBQ.num(m,1),PBQ.num(m,2)]),[[99,1]]);
    assert.strictEqual(state.hostGid,HOST_GID);
    assert.strictEqual(state.latestLands[0].id,1);
    assert.strictEqual(state.latestRanches.length,0);
    assert.strictEqual(state.nextHarvestAt,due);
});

test('好友：业务拒单仍成对退出、不虚报、不熔断', async () => {
    for (const overrides of [{ Harvest: denied108, StealProduce: denied108 }, { Enter: denied108, GetRanchDetail: denied108 }]) {
        const env = scenario({ ...friendHandlers108, ...overrides }, FRIEND_ONLY);
        const state = env.api.__internals.state;
        state.hostGid = HOST_GID;
        const due = state.nextHarvestAt = Date.now() + 60000;
        const lands = state.latestLands = [{id: 83}];
        const ranches = state.latestRanches = [{ranchInstId: 123}];
        const summary = await env.run();
        assert.strictEqual(state.nextHarvestAt, due);
        assert.strictEqual(state.latestLands, lands);
        assert.strictEqual(state.latestRanches, ranches);
        assert.deepStrictEqual([summary.friendHarvested,summary.friendRanchStolen,summary.errors],[0,0,0]);
        assert.strictEqual(state.tripped,false);
        for (const method of ['Leave','LeaveHomestead']) assert.strictEqual(findCalls(env.calls,method).length,1);
    }
});

test('好友：农场单轮访问上限及未加载牧场保护', async () => {
    const reply = new W();
    for (let i=0;i<25;i++) reply.msg(1,friend108(OTHER_GID+i,1,1));
    const env = scenario({ GetAll: () => reply.finish(), Enter: () => EMPTY, Leave: () => EMPTY }, FRIEND_ONLY);
    const state = env.api.__internals.state;
    state.hostGid = HOST_GID;
    state.mcboot = { animal: false, services: {} };
    await env.run();
    assert.strictEqual(findCalls(env.calls,'GetAll').length,1);
    assert.strictEqual(findCalls(env.calls,'Leave').length,20);
});

// ---------------------------------------------------------------------------
// E. 运行
// ---------------------------------------------------------------------------
test('Activity monitor: disabled by default, opt-in only', () => {
    const { api } = loadBot();
    const reports = [];
    const bridge = { reportActivities: json => reports.push(JSON.parse(json)) };
    const scenes = [{ scene: 1, allActivities: [{ id: 1, name: 'A' }] }];
    api.reportActivitySnapshot(scenes, bridge);
    assert.strictEqual(reports.length, 0);
    api.updateConfig({ enabled: false, activityMonitor: true });
    api.reportActivitySnapshot(scenes, bridge);
    assert.strictEqual(reports.length, 1);
    api.updateConfig({ enabled: false, activityMonitor: false });
    api.reportActivitySnapshot(scenes, bridge);
    assert.strictEqual(reports.length, 1);
});

test('Activity monitor: prefer active children to summaries across scenes and preserve int64 IDs', () => {
    const { api } = loadBot();
    api.updateConfig({ enabled: false, activityMonitor: true });
    const id = '9007199254740993';
    let report;
    api.reportActivitySnapshot([
        { scene: 1, allActivities: [{ id }, { id: 2 }, { id: 3, endTime: 1 }] },
        { scene: 2, groups: [{ head: { id: 4, status: 3 }, children: [
            { head: { id, status: 1 }, bodyTag: 135 }, { head: { id: 5, status: 2 } },
            { head: { id: 6, status: 1, startTime: Date.now() + 60000 } }
        ] }] }
    ], { reportActivities: json => { report = JSON.parse(json); } });
    assert.deepStrictEqual(report.map(x => x.id), [id, '2']);
    assert.strictEqual(report[0].scene, 2);
    assert.strictEqual(report[0].bodyTag, 135);
    assert.strictEqual(report[0].supported, false);
    assert.strictEqual(report[0].noAuto, false);
});

// ---------------------------------------------------------------------------
// Activity auto-claim + live discovery + self-only share tests
// ---------------------------------------------------------------------------
function actHead(id, { groupId = 0, type = 0, name = 'Act' + id, startTime = 0, endTime = 0, status = 1, hasRedDot = false } = {}) {
    return new W().int(1, id).int(2, groupId).int(3, type).str(4, name)
        .int(6, startTime).int(7, endTime).int(20, status).bool(23, hasRedDot);
}

function actChild(headOpts, bodyTag, bodyWriter) {
    const w = new W().msg(1, actHead(headOpts.id, headOpts));
    if (bodyTag >= 100) {
        const bytes = bodyWriter ? bodyWriter.finish() : new Uint8Array(0);
        w.tag(bodyTag, 2).varint(bytes.length);
        for (const b of bytes) w.b.push(b);
    }
    return w;
}

function actGroup(headOpts, children = []) {
    const w = new W().msg(1, actHead(headOpts.id, headOpts));
    for (const c of children) w.msg(2, c);
    return w;
}

function parseOperate(call) {
    const activityId = PBQ.num(call.m, 1);
    const cmd = PBQ.num(call.m, 2);
    const payloadTag = Object.keys(call.m).map(Number).find(k => k >= 100) || 0;
    const payload = payloadTag ? PBQ.sub(call.m, payloadTag) : null;
    return { activityId, cmd, payloadTag, payload };
}

test('ActivityCycle: queries both scenes, claims all 13 safe free activity types, uses self-only share, skips ended/deduct/shop', async () => {
    const futureSec = Math.floor(Date.now() / 1000) + 3600;
    const pastSec = Math.floor(Date.now() / 1000) - 3600;

    // Scene 1 groups:
    // Group 1000 (empty children -> fetched via GetGroup): 103 daily_signin, 123 newbie_open, 119 wish_sign (draw+claim), 119 wish_sign (pending)
    // Group 2000: 124 task (share + claimable task + tier), 126 global_count, 112 progress_reward (safe) + 112 (is_deduct=true -> skipped), 110 mega_event (redDot=true & redDot=false)
    // Group 3000 (ended status=2): skipped completely
    const group1000Children = [
        actChild({ id: 1001, name: '每日签到' }, 103, new W().bool(1, false).msg(2, new W().int(1, 77))),
        actChild({ id: 1002, name: '新手开服' }, 123, new W().msg(4, new W().int(1, 1).int(2, 2))),
        actChild({ id: 1003, name: '许愿签抽领' }, 119, new W().int(1, 1)),
        actChild({ id: 1004, name: '许愿签待领' }, 119, new W().int(1, 0).msg(3, new W().int(1, 9).int(2, 1)))
    ];
    const group2000 = actGroup({ id: 2000, name: '农场大促' }, [
        actChild({ id: 2001, name: '活动任务' }, 124, new W()
            .msg(1, new W().int(1, 501).int(4, 1).str(6, '分享给好友一次'))
            .msg(1, new W().int(1, 502).int(4, 2).str(6, '收获作物'))
            .msg(3, new W().int(1, 601).int(4, 2))),
        actChild({ id: 2002, name: '全服计数' }, 126, new W().msg(2, new W().int(1, 88).int(4, 2))),
        actChild({ id: 2003, name: '进度领奖' }, 112, new W().bool(4, false)
            .msg(2, new W().int(1, 31).int(4, 2).bool(5, false))
            .msg(2, new W().int(1, 32).int(4, 2).bool(5, true))),
        actChild({ id: 2004, name: '扣费进度商店' }, 112, new W().bool(4, true)
            .msg(2, new W().int(1, 33).int(4, 2).bool(5, false))),
        actChild({ id: 2005, name: '大促红点' }, 110, new W()),
        actChild({ id: 2006, name: '大促有红点', hasRedDot: true }, 110, new W()),
        actChild({ id: 2007, name: '兑换商店' }, 107, new W().int(1, 1))
    ]);
    const group3000Ended = actGroup({ id: 3000, status: 2, name: '已结束组' }, [
        actChild({ id: 3001, status: 1, name: '已结束组内签到' }, 103, new W().bool(1, false))
    ]);

    // Scene 2 groups (ranch):
    // 122 growth_fund (locked: free tier claimed, paid-only tier skipped), 120 share_reward, 116 charity_flower,
    // 130 maple_market, 125 invite_friend, 131 invite_gift, plus expired child skipped
    const group4000 = actGroup({ id: 4000, name: '牧场活动组', endTime: futureSec }, [
        actChild({ id: 4001, name: '成长基金' }, 122, new W().bool(1, false)
            .msg(3, new W().int(1, 11).int(4, 2).msg(5, buildItem(1001, 50)).bool(6, false))
            .msg(3, new W().int(1, 12).int(4, 2).msg(3, buildItem(1004, 10)).bool(7, false))),
        actChild({ id: 4002, name: '分享有礼' }, 120, new W().msg(1, new W()
            .tag(3, 2).varint(0)
            .msg(5, new W().int(1, 1).int(4, 2))
            .int(7, 10))),
        actChild({ id: 4003, name: '公益献花' }, 116, new W().int(6, 1)
            .msg(9, new W().int(1, 41).bool(3, true).bool(4, false))
            .msg(9, new W().int(1, 42).bool(3, true).bool(4, true))),
        actChild({ id: 4004, name: '枫叶集市' }, 130, new W()
            .tag(1, 2).varint(0)
            .msg(4, new W().bool(6, true))),
        actChild({ id: 4005, name: '邀请好友' }, 125, new W().msg(1, new W().int(1, 71).int(4, 2))),
        actChild({ id: 4006, name: '邀请好礼' }, 131, new W().msg(2, new W().int(1, 81).int(4, 2))),
        actChild({ id: 4007, name: '已过期活动', endTime: pastSec }, 103, new W().bool(1, false))
    ]);

    const env = scenario({
        List: ({ m }) => {
            const scene = PBQ.num(m, 1);
            if (scene === 1) {
                return new W()
                    .msg(1, actGroup({ id: 1000, groupId: 1000, name: '懒加载组' }))
                    .msg(1, group2000)
                    .msg(1, group3000Ended)
                    .finish();
            }
            return new W().msg(1, group4000).finish();
        },
        GetGroup: ({ m }) => {
            assert.strictEqual(PBQ.num(m, 1), 1000);
            return new W().msg(1, actGroup({ id: 1000, groupId: 1000, name: '懒加载组' }, group1000Children)).finish();
        },
        ReportShare: () => EMPTY,
        Operate: () => EMPTY,
        Bag: () => bagReply([[1001, 100]])
    }, { welfare: { ...WELFARE_OFF, autoActivity: true } });

    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/GlobalData.ts', exp => {
        exp('GlobalData', { selfModel: { gid: HOST_GID } });
    });
    exposeTables(env, { ShareDoc: { configs: [{ id: 145, abandon: 0 }] } });
    bagSpy108(env);

    const summary = await env.run();
    await new Promise(setImmediate);

    // Verified all 3 scenes (farm, ranch, restaurant) queried
    const listCalls = findCalls(env.calls, 'List');
    assert.deepStrictEqual(listCalls.map(c => PBQ.num(c.m, 1)), [1, 2, 3]);
    assert.ok(listCalls.every(c => c.service === 'gamepb.activitypb.ActivityService'));

    // GetGroup called once for active empty group 1000 (not for ended group)
    assert.strictEqual(findCalls(env.calls, 'GetGroup').length, 1);

    // Self-only ReportShare triggered by 124 task
    const shares = findCalls(env.calls, 'ReportShare');
    assert.strictEqual(shares.length, 1);
    assert.strictEqual(shares[0].service, 'gamepb.sharepb.ShareService');
    assert.strictEqual(PBQ.num(shares[0].m, 1), 1);
    assert.deepStrictEqual(PBQ.ints(shares[0].m, 2), [HOST_GID]);
    assert.strictEqual(PBQ.num(shares[0].m, 3), 1);
    assert.strictEqual(PBQ.num(shares[0].m, 4), 145);

    // Inspect all Operate calls
    const ops = findCalls(env.calls, 'Operate');
    assert.ok(ops.every(c => c.service === 'gamepb.activitypb.ActivityService'));
    const parsed = ops.map(parseOperate);

    // Never call growth_fund buy/unlock cmds 75 or 100, and never touch ended/deduct/shop/no-red-dot activities
    assert.ok(!parsed.some(o => o.cmd === 75 || o.cmd === 100), 'must never call growth_fund purchase cmds');
    assert.ok(!parsed.some(o => [2004, 2005, 2007, 3001, 4007].includes(o.activityId)), 'must skip deduct/no-reddot/shop/ended/expired');

    const expectedOps = [
        [1001, 4, 103, 77],    // daily_signin
        [1002, 77, 175, 0],    // newbie_open
        [1003, 51, 151, 1],    // wish_sign draw
        [1003, 52, 152, 1],    // wish_sign claim
        [1004, 52, 152, 9],    // wish_sign pending claim
        [2001, 82, 182, 502],  // task claim
        [2001, 83, 183, 601],  // task tier claim
        [2002, 85, 185, 88],   // global_count
        [2003, 25, 125, 31],   // progress_reward (safe)
        [2006, 21, 119, 0],    // mega_event (hasRedDot)
        [4001, 76, 200, 11],   // growth_fund free tier only
        [4002, 70, 153, 0],    // share_reward daily share
        [4002, 74, 157, 0],    // share_reward daily claim
        [4002, 71, 154, 0],    // share_reward milestone
        [4003, 35, 134, 0],    // charity_flower share
        [4003, 37, 136, 41],   // charity_flower personal reward
        [4004, 91, 191, 0],    // maple_market daily 1
        [4004, 98, 198, 0],    // maple_market daily 2
        [4004, 99, 199, 0],    // maple_market red packet
        [4005, 84, 184, 71],   // invite_friend
        [4006, 110, 210, 81]   // invite_gift passes claimable tier_ids
    ];
    assert.deepStrictEqual(
        parsed.map(o => [o.activityId, o.cmd, o.payloadTag, o.payload ? (PBQ.ints(o.payload, 1)[0] || PBQ.num(o.payload, 1)) : 0]),
        expectedOps
    );
    assert.strictEqual(summary.activityClaimed, expectedOps.length);
    assert.match(env.api.__internals.state.lastSummary, new RegExp('活动领奖' + expectedOps.length));
    assert.strictEqual(findCalls(env.calls, 'Bag').length, 1, 'ActivityOperate should mark bagChanged for visual sync');
    assert.strictEqual(env.api.__internals.state.tripped, false);
});

test('ActivityCycle: reports discovered active activities via bridge.reportActivities only when activityMonitor is true', async () => {
    const reports = [];
    const bridge = { reportActivities: json => reports.push(JSON.parse(json)) };
    const handlers = {
        List: ({ m }) => {
            const scene = PBQ.num(m, 1);
            if (scene === 1) {
                return new W()
                    .msg(1, actGroup({ id: 5000, name: '新活动组' }, [
                        actChild({ id: 5001, name: '已知签到' }, 103, new W().bool(1, true)),
                        actChild({ id: 5002, name: '未来新活动' }, 135, new W().int(1, 9))
                    ]))
                    .msg(2, new W().int(1, 5099).str(2, '摘要独有活动'))
                    .finish();
            }
            return new W()
                .msg(2, new W().int(1, 6001).str(2, '牧场摘要活动'))
                .finish();
        }
    };

    // 1) activityMonitor === false: MUST NOT report
    const envOff = scenario(handlers, { welfare: { ...WELFARE_OFF, autoActivity: true }, activityMonitor: false }, { bridge });
    await envOff.run();
    assert.strictEqual(reports.length, 0);

    // 2) activityMonitor === true: reports known, unknown bodyTag (135), and all_activities extras
    const envOn = scenario(handlers, { welfare: { ...WELFARE_OFF, autoActivity: true }, activityMonitor: true }, { bridge });
    await envOn.run();
    assert.strictEqual(reports.length, 1);
    const byId = Object.fromEntries(reports[0].map(e => [e.id, e]));
    assert.strictEqual(byId['5001'].bodyTag, 103);
    assert.strictEqual(byId['5001'].supported, true);
    assert.strictEqual(byId['5001'].scene, 1);
    assert.strictEqual(byId['5002'].bodyTag, 135);
    assert.strictEqual(byId['5002'].supported, false);
    assert.strictEqual(byId['5099'].bodyTag, 0);
    assert.strictEqual(byId['5099'].supported, false);
    assert.strictEqual(byId['6001'].scene, 2);
    assert.strictEqual(byId['6001'].bodyTag, 0);
    assert.strictEqual(byId['6001'].supported, false);
});

test('ActivityCycle: autoActivity=false with activityMonitor=true discovers and reports without calling Operate', async () => {
    const reports = [];
    const bridge = { reportActivities: json => reports.push(JSON.parse(json)) };
    const env = scenario({
        List: ({ m }) => PBQ.num(m, 1) === 1
            ? new W().msg(1, actGroup({ id: 7000, name: '签到组' }, [
                actChild({ id: 7001, name: '可领签到' }, 103, new W().bool(1, false).msg(2, new W().int(1, 1)))
            ])).finish()
            : EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: false }, activityMonitor: true }, { bridge });

    const summary = await env.run();
    assert.strictEqual(summary.activityClaimed, 0);
    assert.strictEqual(findCalls(env.calls, 'List').length, 3);
    assert.strictEqual(findCalls(env.calls, 'Operate').length, 0, 'must not call Operate when autoActivity is false');
    assert.strictEqual(reports.length, 1);
    assert.ok(reports[0].some(e => e.id === '7001' && e.bodyTag === 103 && e.supported === true));
});

test('ActivityCycle: failed ActivityService.Operate does not trip breaker and continues remaining activities', async () => {
    const env = scenario({
        List: ({ m }) => PBQ.num(m, 1) === 1
            ? new W().msg(1, actGroup({ id: 8000, name: '容错组' }, [
                actChild({ id: 8001, name: '失败签到' }, 103, new W().bool(1, false).msg(2, new W().int(1, 1))),
                actChild({ id: 8002, name: '成功新手' }, 123, new W().msg(4, new W().int(1, 1).int(2, 2)))
            ])).finish()
            : EMPTY,
        Operate: ({ m }) => PBQ.num(m, 1) === 8001
            ? { code: 500, body: EMPTY, message: 'already claimed' }
            : EMPTY
    }, { errorThreshold: 1, welfare: { ...WELFARE_OFF, autoActivity: true } });

    const summary = await env.run();
    assert.strictEqual(findCalls(env.calls, 'Operate').length, 2);
    assert.strictEqual(summary.activityClaimed, 1);
    assert.strictEqual(env.api.__internals.state.tripped, false);
    assert.strictEqual(env.api.__internals.state.consecutiveErrors, 0);
    assert.ok(env.api.getDiagnostics().logs.some(l =>
        l.level === 'warn' && l.msg.includes('activityId=8001') && l.msg.includes('cmd=4') && l.msg.includes('bodyTag=103')));
});

test('DailyTask: incomplete share task triggers self-only ReportShare once without messaging friends', async () => {
    const env = scenario({
        TaskInfo: () => {
            const ti = new W()
                .msg(1, new W().int(1, 901).int(2, 0).bool(3, false).bool(4, true).int(6, 1).str(9, '每日分享农场给好友').int(10, 2))
                .msg(1, new W().int(1, 902).int(2, 0).bool(3, false).bool(4, true).int(6, 1).str(9, '转发晒图一次').int(10, 2))
                .msg(1, new W().int(1, 903).int(2, 1).bool(3, false).bool(4, true).int(6, 1).str(9, '浇水1次').int(10, 2));
            return new W().msg(1, ti.finish()).finish();
        },
        ReportShare: () => EMPTY,
        BatchClaimTaskReward: () => EMPTY
    }, { farm: { ...FARM_OFF, dailyTask: true } });

    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/GlobalData.ts', exp => {
        exp('GlobalData', { selfModel: { gid: HOST_GID } });
    });
    exposeTables(env, { ShareDoc: { configs: [{ id: 155, abandon: 0 }] } });

    const summary = await env.run();
    assert.strictEqual(summary.farmTasks, 1);
    const shares = findCalls(env.calls, 'ReportShare');
    assert.strictEqual(shares.length, 1, 'should report self share at most once per shareId per cycle');
    assert.strictEqual(shares[0].service, 'gamepb.sharepb.ShareService');
    assert.strictEqual(PBQ.num(shares[0].m, 1), 1);
    assert.deepStrictEqual(PBQ.ints(shares[0].m, 2), [HOST_GID]);
    assert.strictEqual(PBQ.num(shares[0].m, 3), 1);
    assert.strictEqual(PBQ.num(shares[0].m, 4), 155);
    assert.ok(!env.calls.some(c => /Chat|SendMsg|Friend/.test(c.method)), 'must never send messages to friends');
});

// ---------------------------------------------------------------------------
// Dec-25 Pasture fixes & activity guard tests
// ---------------------------------------------------------------------------
test('Pasture Dec-25: lazy-loads mcRes bundle and config tables when MCAnimalConfig is initially empty', async () => {
    const steps = [];
    const tables = { MCAnimalConfig: { configs: [] }, MCAnimalMutation: { configs: [] }, MCAnimalShine: { configs: [] } };
    let registered = false;
    const env = scenario({
        GetRanchDetail: () => new W().msg(1, ranchDetail(9101, 2, 1, [])).finish(),
        Bag: () => bagReply([[8801, 1], [8802, 1]]), GetBag: () => EMPTY,
        PlaceAnimal: () => new W().msg(1, ranchDetail(9101, 2, 1, [{ id: 70 }, { id: 70 }])).finish()
    }, { ranch: { ...RANCH_OFF, enabled: true, place: true } });

    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/PastureWorld.ts', exp => {
        exp('PastureWorld', {
            registerConfigs() {
                registered = true;
                steps.push('registerConfigs');
            }
        });
    });
    env.api.__internals.state.oops.res = {
        async loadBundle(name) {
            steps.push(['loadBundle', name]);
            return { name };
        }
    };
    env.api.__internals.state.oops.configFactory = {
        getConfig: name => tables[name],
        async preloadRawConfigs(opts) {
            steps.push(['preloadRawConfigs', Array.from(opts.names)]);
        },
        parseConfigSync(name) {
            steps.push(['parseConfigSync', name]);
            if (registered && name === 'MCAnimalConfig') {
                tables.MCAnimalConfig.configs = [{ id: 70, husbandry_type: 'coop', cub_item_id: 8801 }];
            }
            if (registered && name === 'MCAnimalShine') {
                tables.MCAnimalShine.configs = [{ animal_id: 70, cub_item_id: 8802 }];
            }
        }
    };

    const summary = await env.run();
    assert.strictEqual(summary.ranchPlaced, 2);
    assert.deepStrictEqual(steps, [
        ['loadBundle', 'mcRes'],
        'registerConfigs',
        ['preloadRawConfigs', ['MCAnimalConfig', 'MCAnimalMutation', 'MCAnimalShine', 'MCFacilityConfig']],
        ['parseConfigSync', 'MCAnimalConfig'],
        ['parseConfigSync', 'MCAnimalMutation'],
        ['parseConfigSync', 'MCAnimalShine'],
        ['parseConfigSync', 'MCFacilityConfig']
    ]);
    const [place] = findCalls(env.calls, 'PlaceAnimal');
    assert.deepStrictEqual(placedItems(place), [[9101, 70, 0], [9101, 70, 8802]]);
    assert.ok(env.api.getDiagnostics().logs.some(l => l.msg.includes('已懒加载牧场配置表')));

    // Second run: configs already present -> no-op (no reload)
    steps.length = 0;
    await env.run();
    assert.deepStrictEqual(steps, []);
});

test('Pasture Dec-25: lazy-load rejection never throws or trips circuit breaker', async () => {
    const env = scenario({
        GetRanchDetail: () => new W().msg(1, ranchDetail(9102, 1, 1, [])).finish(),
        Bag: () => EMPTY, GetBag: () => EMPTY, ShopProfiles: () => EMPTY
    }, { ranch: { ...RANCH_OFF, enabled: true, place: true } });
    env.api.__internals.state.oops.res = {
        loadBundle: () => Promise.reject(new Error('bundle missing'))
    };
    env.api.__internals.state.oops.configFactory = { getConfig: () => null };
    const summary = await env.run();
    assert.strictEqual(summary.ranchPlaced, 0);
    assert.strictEqual(summary.errors, 0);
    assert.strictEqual(env.api.__internals.state.tripped, false);
});

test('Pasture Dec-25: resolveCubItem supports new {cubItemId, mutationType} shape, shine_item_id, and legacy isGiant fallback', async () => {
    // 1) New Dec-25 resolveCubItem shape (normal, giant, shine) -> encodes tag 4 (cub_item_id), tag 3 omitted
    const envNew = scenario({
        GetRanchDetail: () => new W().msg(1, ranchDetail(9201, 3, 1, [])).finish(),
        Bag: () => bagReply([[8101, 1], [8102, 1], [8103, 1]]), GetBag: () => EMPTY,
        PlaceAnimal: () => new W().msg(1, ranchDetail(9201, 3, 1, [{ id: 70 }, { id: 70 }, { id: 70 }])).finish()
    }, { ranch: { ...RANCH_OFF, enabled: true, place: true } });
    const animal = { id: 70, husbandry_type: 'coop' };
    defineAndRun({ system: envNew.sandbox.System }, 'chunks:///_virtual/MCAnimalConfigHelper.ts', exp => {
        exp('MCAnimalConfigHelper', {
            getAllAnimals: () => [animal],
            resolveCubItem: id => {
                if (id === 8101) return { animal, animalId: 70, mutationType: 0, cubItemId: 0 };
                if (id === 8102) return { animal, animalId: 70, mutationType: 1, cubItemId: 8102 };
                if (id === 8103) return { animal, animalId: 70, mutationType: 2, cubItemId: 8103 };
                return null;
            }
        });
    });
    assert.strictEqual((await envNew.run()).ranchPlaced, 3);
    assert.deepStrictEqual(placedItems(findCalls(envNew.calls, 'PlaceAnimal')[0]), [
        [9201, 70, 0], [9201, 70, 8102], [9201, 70, 8103]
    ]);

    // 2) Legacy isGiant fallback + MCAnimalConfig.shine_item_id without helper
    const envLegacy = scenario({
        GetRanchDetail: () => new W().msg(1, ranchDetail(9202, 2, 1, [])).finish(),
        Bag: () => bagReply([[8201, 1], [8202, 1]]), GetBag: () => EMPTY,
        PlaceAnimal: () => new W().msg(1, ranchDetail(9202, 2, 1, [{ id: 70 }, { id: 70 }])).finish()
    }, { ranch: { ...RANCH_OFF, enabled: true, place: true } });
    exposeTables(envLegacy, {
        MCAnimalConfig: { configs: [{ id: 70, husbandry_type: 'coop', cub_item_id: 8200, shine_item_id: 8202 }] }
    });
    defineAndRun({ system: envLegacy.sandbox.System }, 'chunks:///_virtual/MCAnimalConfigHelper.ts', exp => {
        exp('MCAnimalConfigHelper', {
            getAllAnimals: () => [{ id: 70, husbandry_type: 'coop', cub_item_id: 8200, shine_item_id: 8202 }],
            resolveCubItem: id => id === 8201 ? { animal, animalId: 70, isGiant: true, giantCubItemId: 8201 } : null
        });
    });
    assert.strictEqual((await envLegacy.run()).ranchPlaced, 2);
    assert.deepStrictEqual(placedItems(findCalls(envLegacy.calls, 'PlaceAnimal')[0]), [
        [9202, 70, 8201], [9202, 70, 8202]
    ]);
});

test('Pasture Dec-25: auto TriggerProduce runs for canDeliver animals and updates ranches + summary', async () => {
    const dueDeliver = TEST_NOW + 600000;
    const env = scenario({
        GetRanchDetail: () => new W()
            .msg(1, ranchDetail(9301, 4, 1, [
                { id: 70, canDeliver: true },
                { id: 71, canDeliver: false }
            ]))
            .msg(1, ranchDetail(9302, 4, 2, [
                { id: 72, canDeliver: true }
            ])).finish(),
        TriggerProduce: () => new W()
            .msg(1, ranchDetail(9301, 4, 1, [
                { id: 70, canDeliver: false, deliveringUntilMs: dueDeliver },
                { id: 71, canDeliver: false }
            ]))
            .msg(1, ranchDetail(9302, 4, 2, [
                { id: 72, canDeliver: false, deliveringUntilMs: dueDeliver + 1000 }
            ])).finish()
    }, { ranch: { ...RANCH_OFF, enabled: true, harvest: true } }, fakeClock().sandbox);
    env.api.__internals.state.hostGid = HOST_GID;

    const summary = await env.run();
    assert.strictEqual(summary.ranchProduced, 2);
    assert.match(env.api.__internals.state.lastSummary, /赶生产2/);
    const [tp] = findCalls(env.calls, 'TriggerProduce');
    assert.ok(tp, 'should call AnimalService.TriggerProduce');
    assert.strictEqual(tp.service, 'gamepb.animalpb.AnimalService');
    assert.strictEqual(PBQ.num(tp.m, 1), HOST_GID);
    assert.deepStrictEqual(
        PBQ.subs(tp.m, 2).map(t => [PBQ.num(t, 1), PBQ.num(t, 2)]),
        [[9301, 1000], [9302, 1000]]
    );
    assert.strictEqual(env.api.getDiagnostics().ranchNextAt, dueDeliver);
    assert.strictEqual(env.api.getDiagnostics().nextHarvestReason, '牧场交付完成');
});

test('Pasture Dec-25: HomesteadService.AllCells discovers multiple ranches and feed machines directly without GetBuildingList', async () => {
    function facilityRanch(instId, ranchId) {
        return new W().int(1, instId).int(2, 10).int(3, 1).msg(20, new W().int(1, ranchId));
    }
    function facilityFeedMachine(instId, { feedCount = 0, isOwner = true, status = 1 } = {}) {
        return new W().int(1, instId).int(2, 20).int(3, 2)
            .msg(21, new W().int(1, feedCount).int(2, 5).int(4, 0).bool(7, isOwner).int(8, status));
    }
    const env = scenario({
        AllCells: () => new W()
            .msg(4, facilityRanch(5001, 9401))
            .msg(4, facilityRanch(5002, 9402))
            .msg(4, facilityFeedMachine(8401, { feedCount: 0, isOwner: true, status: 1 }))
            .msg(4, facilityFeedMachine(8402, { feedCount: 50, isOwner: true, status: 0 }))
            .msg(4, facilityFeedMachine(8403, { feedCount: 0, isOwner: false, status: 1 }))
            .msg(4, facilityFeedMachine(8404, { feedCount: 3, isOwner: true, status: 2 }))
            .finish(),
        GetRanchDetail: () => new W()
            .msg(1, ranchDetail(9401, 2, 1, []))
            .msg(1, ranchDetail(9402, 2, 2, [])).finish(),
        AddFeed: () => new W().msg(1, new W().int(1, 10).int(8, 0)).finish()
    }, { ranch: { ...RANCH_OFF, enabled: true, feed: true } });
    env.api.__internals.state.hostGid = HOST_GID;

    const summary = await env.run();
    const [allCells] = findCalls(env.calls, 'AllCells');
    assert.strictEqual(allCells.service, 'gamepb.homesteadpb.HomesteadService');
    const [detail] = findCalls(env.calls, 'GetRanchDetail');
    assert.deepStrictEqual(PBQ.ints(detail.m, 2), [9401, 9402]);
    assert.strictEqual(findCalls(env.calls, 'GetBuildingList').length, 0, 'AllCells feed machines skip GetBuildingList');
    assert.strictEqual(findCalls(env.calls, 'GetFacilityDetail').length, 0, 'AllCells feed machines skip GetFacilityDetail');
    const adds = findCalls(env.calls, 'AddFeed');
    assert.deepStrictEqual(adds.map(c => PBQ.num(c.m, 1)), [8401, 8404]);
    assert.strictEqual(summary.ranchGrass, 20);
    assert.strictEqual(env.api.__internals.state.tripped, false);
});

test('Pasture Dec-25: AllCells empty/rejected falls back gracefully to GetRanchDetail + GetBuildingList + GetFacilityDetail', async () => {
    const env = scenario({
        AllCells: () => ({ code: 500, body: EMPTY, message: 'unavailable' }),
        GetRanchDetail: () => new W().msg(1, ranchDetail(9501, 2, 1, [])).finish(),
        GetBuildingList: () => new W().msg(1, new W().int(1, 8501).int(2, 3).int(3, 1)).finish(),
        GetFacilityDetail: () => new W().msg(1, new W().int(1, 8501)
            .msg(21, new W().int(1, 0).bool(7, true).int(8, 1))).finish(),
        AddFeed: () => EMPTY
    }, { ranch: { ...RANCH_OFF, enabled: true, feed: true } });

    const summary = await env.run();
    assert.strictEqual(summary.ranchGrass, 10);
    assert.strictEqual(findCalls(env.calls, 'GetBuildingList').length, 1);
    assert.strictEqual(findCalls(env.calls, 'GetFacilityDetail').length, 1);
    assert.strictEqual(env.api.__internals.state.tripped, false);
});

test('ActivityCycle: guards zero rewardId in daily_signin and zero pendingId in wish_sign', async () => {
    const env = scenario({
        List: ({ m }) => PBQ.num(m, 1) === 1
            ? new W().msg(1, actGroup({ id: 8100, name: '零ID保护组' }, [
                actChild({ id: 8101, name: '空奖励签到' }, 103, new W().bool(1, false)),
                actChild({ id: 8102, name: '零ID待领许愿签' }, 119, new W().int(1, 0).msg(3, new W().int(1, 0).int(2, 1)))
            ])).finish()
            : EMPTY,
        Operate: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: true } });

    const summary = await env.run();
    assert.strictEqual(summary.activityClaimed, 0);
    assert.strictEqual(findCalls(env.calls, 'Operate').length, 0);
});

test('ActivityCycle: bodyTag=102 shop claims strictly 100% free eligible goods capped at 5 per shop', async () => {
    function shopGoodsEntry(id, opts = {}) {
        const w = new W().int(1, id);
        const items = opts.items !== undefined ? opts.items : [[1001, 10]];
        for (const [iid, cnt] of items) { w.msg(2, new W().int(1, iid).int(2, cnt)); }
        for (const [cid, cnt] of (opts.costs || [])) { w.msg(3, new W().int(1, cid).int(2, cnt)); }
        if (opts.limit) { w.int(4, opts.limit); }
        if (opts.purchased) { w.int(5, opts.purchased); }
        if (opts.diamond) { w.int(9, opts.diamond); }
        for (const sat of (opts.condHints || [])) { w.msg(13, new W().str(1, 'cond').bool(3, sat)); }
        if (opts.hide) { w.bool(17, true); }
        if (opts.blocked) { w.bool(18, true); }
        return w;
    }

    const shopBody = new W()
        .msg(1, shopGoodsEntry(0))                                          // skip: id <= 0
        .msg(1, shopGoodsEntry(101))                                        // CLAIM #1: empty cost
        .msg(1, shopGoodsEntry(102, { costs: [[1001, 0]] }))                // CLAIM #2: zero cost count
        .msg(1, shopGoodsEntry(103, { costs: [[1001, 50]] }))               // skip: paid item cost
        .msg(1, shopGoodsEntry(104, { diamond: 10 }))                       // skip: diamond cost > 0
        .msg(1, shopGoodsEntry(105, { hide: true }))                        // skip: is_hide
        .msg(1, shopGoodsEntry(106, { blocked: true }))                     // skip: blocked_by_ownership
        .msg(1, shopGoodsEntry(107, { condHints: [true, false] }))          // skip: unsatisfied cond_hint
        .msg(1, shopGoodsEntry(108, { limit: 1, purchased: 1 }))            // skip: sold out
        .msg(1, shopGoodsEntry(109, { items: [] }))                         // skip: empty rewards
        .msg(1, shopGoodsEntry(110, { condHints: [true], limit: 2, purchased: 1 })) // CLAIM #3
        .msg(1, shopGoodsEntry(111))                                        // CLAIM #4
        .msg(1, shopGoodsEntry(112))                                        // CLAIM #5
        .msg(1, shopGoodsEntry(113));                                       // skip: cap 5 per shop

    const env = scenario({
        List: ({ m }) => PBQ.num(m, 1) === 1
            ? new W().msg(1, actGroup({ id: 8200, type: 1, name: '商店组' }, [
                actChild({ id: 8201, type: 3, name: '活动商店' }, 102, shopBody)
            ])).finish()
            : EMPTY,
        Operate: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: true } });

    const summary = await env.run();
    const ops = findCalls(env.calls, 'Operate').map(parseOperate);
    assert.deepStrictEqual(
        ops.map(o => [o.activityId, o.cmd, o.payloadTag, PBQ.num(o.payload, 1), PBQ.num(o.payload, 2)]),
        [
            [8201, 1, 101, 101, 1],
            [8201, 1, 101, 102, 1],
            [8201, 1, 101, 110, 1],
            [8201, 1, 101, 111, 1],
            [8201, 1, 101, 112, 1]
        ]
    );
    assert.strictEqual(summary.activityClaimed, 5);
});

test('ActivityCycle: bodyTag=105 lottery uses free_count only (paid_count=0) and caps at 5', async () => {
    const env = scenario({
        List: ({ m }) => PBQ.num(m, 1) === 1
            ? new W().msg(1, actGroup({ id: 8300, type: 1, name: '抽奖组' }, [
                actChild({ id: 8301, type: 8, name: '有免费抽奖' }, 105, new W().int(1, 8).int(3, 10).int(7, 100)),
                actChild({ id: 8302, type: 8, name: '仅付费抽奖' }, 105, new W().int(1, 0).int(3, 10).int(7, 100))
            ])).finish()
            : EMPTY,
        Operate: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: true } });

    const summary = await env.run();
    const ops = findCalls(env.calls, 'Operate').map(parseOperate);
    assert.strictEqual(ops.length, 1);
    assert.strictEqual(ops[0].activityId, 8301);
    assert.strictEqual(ops[0].cmd, 9);
    assert.strictEqual(ops[0].payloadTag, 107);
    assert.strictEqual(PBQ.num(ops[0].payload, 1), 5);
    assert.strictEqual(PBQ.num(ops[0].payload, 2), 0);
    assert.strictEqual(summary.activityClaimed, 1);
});

test('ActivityCycle: bodyTag=109 friend_recall claims recall reward (field 5) and return gift (field 15), ignoring field 12 buff expire time', async () => {
    const env = scenario({
        List: ({ m }) => PBQ.num(m, 1) === 1
            ? new W().msg(1, actGroup({ id: 8400, type: 1, name: '召回组' }, [
                actChild({ id: 8401, type: 11, name: '召回可领' }, 109, new W().int(5, 2).int(15, 1)),
                actChild({ id: 8402, type: 11, name: '仅有buff过期时间' }, 109, new W().int(5, 0).int(12, 1799999999).int(15, 0))
            ])).finish()
            : EMPTY,
        Operate: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: true } });

    const summary = await env.run();
    const ops = findCalls(env.calls, 'Operate').map(parseOperate);
    assert.deepStrictEqual(
        ops.map(o => [o.activityId, o.cmd, o.payloadTag]),
        [
            [8401, 19, 117],
            [8401, 20, 118]
        ]
    );
    assert.strictEqual(summary.activityClaimed, 2);
});

test('ActivityCycle: bodyTag=120 share_reward skips cmd=70 when first_share_reward=0 and no first_share red dot, runs cmd=70 otherwise', async () => {
    const env = scenario({
        List: ({ m }) => PBQ.num(m, 1) === 1
            ? new W().msg(1, actGroup({ id: 8500, type: 1, name: '分享组' }, [
                // WishShareManager style: first_share_reward=0, red_dots.first_share=false -> skip cmd=70, keep cmd=74 & 71
                actChild({ id: 8501, type: 24, name: '雪乡围炉·有福同享' }, 120, new W().msg(1, new W()
                    .tag(3, 2).varint(0)
                    .msg(5, new W().int(1, 1).int(4, 2))
                    .int(7, 0)
                    .msg(8, new W().bool(1, true).bool(4, false)))),
                // HappyShare style: first_share_reward > 0 -> run cmd=70 + cmd=74
                actChild({ id: 8502, type: 24, name: '快乐分享' }, 120, new W().msg(1, new W()
                    .tag(3, 2).varint(0)
                    .int(7, 20))),
                // Red-dot first_share=true even if first_share_reward=0 -> run cmd=70
                actChild({ id: 8503, type: 24, name: '红点首次分享' }, 120, new W().msg(1, new W()
                    .msg(3, new W().bool(2, false).bool(3, true))
                    .int(7, 0)
                    .msg(8, new W().bool(4, true))))
            ])).finish()
            : EMPTY,
        Operate: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: true } });

    const summary = await env.run();
    const ops = findCalls(env.calls, 'Operate').map(parseOperate);
    assert.deepStrictEqual(
        ops.map(o => [o.activityId, o.cmd, o.payloadTag]),
        [
            [8501, 74, 157],
            [8501, 71, 154],
            [8502, 70, 153],
            [8502, 74, 157],
            [8503, 70, 153]
        ]
    );
    assert.strictEqual(summary.activityClaimed, 5);
});

test('ActivityCycle & reportActivitySnapshot: skips GROUP/CLIENT_DISPLAY shells, marks noAuto tags, fetches GetGroup for summary-only groups, keeps unknown bodyTag as 待适配', async () => {
    const reports = [];
    const bridge = { reportActivities: json => reports.push(JSON.parse(json)) };
    const env = scenario({
        List: ({ m }) => {
            if (PBQ.num(m, 1) === 1) {
                return new W()
                    .msg(1, actGroup({ id: 2026122200, type: 1, name: '雪乡围炉组' }, [
                        actChild({ id: 2026122201, type: 5, name: '纯展示页' }, 100, new W()),
                        actChild({ id: 2026122202, type: 6, name: '收获掉落' }, 117, new W()),
                        actChild({ id: 2026122203, type: 36, name: '祈愿池' }, 133, new W()),
                        actChild({ id: 2026122204, type: 99, name: '未知未来活动' }, 199, new W().int(1, 1))
                    ]))
                    // Summary also lists group wrapper ID (must be suppressed) + summary-only group 开启新田园 (fetched via GetGroup)
                    .msg(2, new W().int(1, 2026122200).str(2, '雪乡围炉组'))
                    .msg(2, new W().int(1, 2026092200).str(2, '开启新田园'))
                    .msg(2, new W().int(1, 2026092201).str(2, '开启新田园'))
                    .finish();
            }
            return EMPTY;
        },
        GetGroup: ({ m }) => {
            assert.strictEqual(PBQ.num(m, 1), 2026092200);
            return new W().msg(1, actGroup({ id: 2026092200, type: 1, name: '开启新田园' }, [
                actChild({ id: 2026092201, groupId: 2026092200, type: 25, name: '开启新田园' }, 123,
                    new W().msg(4, new W().int(1, 1).int(2, 2)))
            ])).finish();
        },
        Operate: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: true }, activityMonitor: true }, { bridge });

    const summary = await env.run();

    // GetGroup called once for summary-only group 2026092200 (2026092201 already covered after fetch)
    assert.strictEqual(findCalls(env.calls, 'GetGroup').length, 1);
    assert.strictEqual(summary.activityClaimed, 1, 'should claim active newbie_open fetched from summary-only group');

    assert.strictEqual(reports.length, 1);
    const byId = Object.fromEntries(reports[0].map(e => [e.id, e]));
    assert.strictEqual(byId['2026122200'], undefined, 'GROUP wrapper shell must not be emitted');
    assert.strictEqual(byId['2026122201'], undefined, 'CLIENT_DISPLAY must not be emitted');
    assert.strictEqual(byId['2026092200'], undefined, 'fetched GROUP wrapper shell must not be emitted');

    assert.strictEqual(byId['2026122202'].bodyTag, 117);
    assert.strictEqual(byId['2026122202'].supported, false);
    assert.strictEqual(byId['2026122202'].noAuto, true);

    assert.strictEqual(byId['2026122203'].bodyTag, 133);
    assert.strictEqual(byId['2026122203'].supported, false);
    assert.strictEqual(byId['2026122203'].noAuto, true);

    assert.strictEqual(byId['2026122204'].bodyTag, 199);
    assert.strictEqual(byId['2026122204'].supported, false);
    assert.strictEqual(byId['2026122204'].noAuto, false);

    assert.strictEqual(byId['2026092201'].bodyTag, 123);
    assert.strictEqual(byId['2026092201'].supported, true);
    assert.strictEqual(byId['2026092201'].noAuto, false);

    // Also verify direct reportActivitySnapshot type fallback for body-less summaries
    const directReports = [];
    env.api.reportActivitySnapshot([{
        scene: 1,
        allActivities: [
            { id: 9001, type: 1, name: '壳' },
            { id: 9002, type: 5, name: '纯展示' },
            { id: 9003, type: 25, name: '开启新田园摘要' },
            { id: 9004, type: 6, name: '掉落摘要' },
            { id: 9005, type: 0, name: '未知摘要' }
        ]
    }], { reportActivities: json => directReports.push(JSON.parse(json)) });
    assert.strictEqual(directReports.length, 1);
    const directById = Object.fromEntries(directReports[0].map(e => [e.id, e]));
    assert.strictEqual(directById['9001'], undefined);
    assert.strictEqual(directById['9002'], undefined);
    assert.strictEqual(directById['9003'].supported, true);
    assert.strictEqual(directById['9003'].noAuto, false);
    assert.strictEqual(directById['9004'].supported, false);
    assert.strictEqual(directById['9004'].noAuto, true);
    assert.strictEqual(directById['9005'].supported, false);
    assert.strictEqual(directById['9005'].noAuto, false);
});

// ---------------------------------------------------------------------------
// Dec-29 Activity Engine fixes, Pet Travel automation, and Fruit Sell fixes
// ---------------------------------------------------------------------------
test('ActivityCycle Dec-29: queries scene 3 (RESTAURANT) and fetches >6 active groups (9 groups) without truncation', async () => {
    const reports = [];
    const bridge = { reportActivities: json => reports.push(JSON.parse(json)) };
    const groupIds = [2026120100, 2026120200, 2026120300, 2026120400, 2026120500, 2026120600, 2026120700, 2026122600, 2026122800];
    const env = scenario({
        List: ({ m }) => {
            const scene = PBQ.num(m, 1);
            if (scene === 1) {
                const w = new W();
                for (let i = 0; i < 8; i++) {
                    w.msg(1, actGroup({ id: groupIds[i], groupId: groupIds[i], type: 1, name: '农场组' + (i + 1) }));
                }
                return w.finish();
            }
            if (scene === 3) {
                return new W()
                    .msg(1, actGroup({ id: groupIds[8], groupId: groupIds[8], type: 1, name: '餐厅开业大吉组' }))
                    .finish();
            }
            return EMPTY;
        },
        GetGroup: ({ m }) => {
            const gid = PBQ.num(m, 1);
            const childId = gid + 1;
            return new W().msg(1, actGroup({ id: gid, groupId: gid, type: 1, name: '组' + gid }, [
                actChild({ id: childId, groupId: gid, type: 4, name: '签到' + childId }, 103,
                    new W().bool(1, false).msg(2, new W().int(1, 1)))
            ])).finish();
        },
        Operate: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: true }, activityMonitor: true }, { bridge });

    const summary = await env.run();
    const listScenes = findCalls(env.calls, 'List').map(c => PBQ.num(c.m, 1));
    assert.deepStrictEqual(listScenes, [1, 2, 3]);
    assert.strictEqual(findCalls(env.calls, 'GetGroup').length, 9, 'all 9 active groups must be fetched without cap=6 truncation');
    assert.strictEqual(summary.activityClaimed, 9);
    assert.strictEqual(reports.length, 1);
    const restEntry = reports[0].find(e => e.id === '2026122801');
    assert.ok(restEntry, 'scene 3 activity must be reported in activity monitor');
    assert.strictEqual(restEntry.scene, 3);
    assert.strictEqual(restEntry.bodyTag, 103);
    assert.strictEqual(restEntry.supported, true);
});

test('ActivityCycle Dec-29: bodyTag=122 growth_fund supports flat condition-reached free tiers AND grouped tracks (field 10), dedups tiers, never buys/unlocks', async () => {
    const flatBody = new W()
        .bool(1, false) // locked pass
        // tier 1: state=1 (LOCKED) but conditions[].reached(4)=true -> free_reward claimable!
        .msg(3, new W().int(1, 1).int(4, 1)
            .msg(2, new W().str(1, 'score').int(2, 100).int(3, 100).bool(4, true))
            .msg(5, buildItem(1001, 50)).bool(6, false)
            .msg(3, buildItem(1004, 10)).bool(7, false))
        // tier 2: state=1, conditions[].reached=false -> NOT claimable
        .msg(3, new W().int(1, 2).int(4, 1)
            .msg(2, new W().str(1, 'score').int(2, 50).int(3, 200).bool(4, false))
            .msg(5, buildItem(1001, 50)).bool(6, false))
        // tier 3: reached=true, free_claimed=true, pass locked -> NOT claimable
        .msg(3, new W().int(1, 3).int(4, 1)
            .msg(2, new W().str(1, 'score').int(2, 300).int(3, 300).bool(4, true))
            .msg(5, buildItem(1001, 50)).bool(6, true)
            .msg(3, buildItem(1004, 10)).bool(7, false))
        // tier 4: server claimable flag (field 10) = true -> claimable
        .msg(3, new W().int(1, 4).int(4, 1).bool(10, true).msg(5, buildItem(1001, 20)).bool(6, false));

    const groupedBody = new W()
        .bool(1, false)
        // duplicate tier 101 in flat tiers AND group 1 -> must only claim once!
        .msg(3, new W().int(1, 101).int(4, 1).bool(9, true).msg(5, buildItem(1001, 10)).bool(6, false))
        // group 1 (free track: active even when unlocked=false)
        .msg(10, new W().int(1, 1).bool(2, false)
            .msg(3, new W().int(1, 101).bool(9, true).msg(3, buildItem(1001, 10)).bool(7, false))
            .msg(3, new W().int(1, 102).bool(9, true).msg(3, buildItem(1001, 20)).bool(7, false))
            .msg(3, new W().int(1, 103).bool(9, true).msg(3, buildItem(1001, 30)).bool(7, true)) // already claimed
            .msg(3, new W().int(1, 104).bool(9, false).msg(3, buildItem(1001, 40)).bool(7, false))) // not reached
        // group 2 (paid track, locked -> skipped)
        .msg(10, new W().int(1, 2).bool(2, false)
            .msg(3, new W().int(1, 201).bool(9, true).msg(3, buildItem(1004, 50)).bool(7, false)))
        // group 3 (paid track, unlocked -> claimed)
        .msg(10, new W().int(1, 3).bool(2, true)
            .msg(3, new W().int(1, 301).bool(9, true).msg(3, buildItem(1004, 60)).bool(7, false)));

    const env = scenario({
        List: ({ m }) => PBQ.num(m, 1) === 1
            ? new W().msg(1, actGroup({ id: 9100, type: 1, name: '通行证组' }, [
                actChild({ id: 9101, type: 23, name: '川蜀纪行' }, 122, flatBody),
                actChild({ id: 9102, type: 23, name: '爆单计划' }, 122, groupedBody)
            ])).finish()
            : EMPTY,
        Operate: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: true } });

    const summary = await env.run();
    const ops = findCalls(env.calls, 'Operate').map(parseOperate);
    assert.ok(!ops.some(o => [75, 100, 102, 103].includes(o.cmd)), 'must NEVER call unlock/buy_exp/buy_offer/send_gift');
    assert.deepStrictEqual(
        ops.map(o => [o.activityId, o.cmd, o.payloadTag, PBQ.num(o.payload, 1)]),
        [
            [9101, 76, 200, 1],
            [9101, 76, 200, 4],
            [9102, 76, 200, 101],
            [9102, 76, 200, 102],
            [9102, 76, 200, 301]
        ]
    );
    assert.strictEqual(summary.activityClaimed, 5);
});

test('ActivityCycle Dec-29: bodyTag=131 invite_gift sends tier_ids in InviteGiftClaimAllReq and claims self welfare when eligible', async () => {
    const body = new W()
        .int(1, 3)
        .msg(2, new W().int(1, 10).int(4, 3)) // claimed
        .msg(2, new W().int(1, 20).int(4, 2)) // claimable
        .msg(2, new W().int(1, 30).int(4, 2)) // claimable
        .msg(2, new W().int(1, 40).int(4, 1)) // locked
        .msg(3, new W().int(1, 2).msg(3, buildItem(1001, 500)).bool(6, false)) // matching my_invitee_type=2, unclaimed
        .msg(3, new W().int(1, 1).msg(3, buildItem(1001, 200)).bool(6, true))
        .int(4, 2); // my_invitee_type = 2

    const env = scenario({
        List: ({ m }) => PBQ.num(m, 1) === 3
            ? new W().msg(1, actGroup({ id: 9200, type: 1, name: '餐厅相聚组' }, [
                actChild({ id: 9201, type: 34, name: '餐厅相聚' }, 131, body)
            ])).finish()
            : EMPTY,
        Operate: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: true } });

    const summary = await env.run();
    const ops = findCalls(env.calls, 'Operate').map(parseOperate);
    assert.strictEqual(ops.length, 2);
    assert.strictEqual(ops[0].activityId, 9201);
    assert.strictEqual(ops[0].cmd, 110);
    assert.strictEqual(ops[0].payloadTag, 210);
    assert.deepStrictEqual(PBQ.ints(ops[0].payload, 1), [20, 30]);
    assert.strictEqual(ops[1].activityId, 9201);
    assert.strictEqual(ops[1].cmd, 112);
    assert.strictEqual(ops[1].payloadTag, 212);
    assert.strictEqual(summary.activityClaimed, 2);
});

test('ActivityCycle Dec-29: bodyTag=134 report (AnnualReport) claims unclaimed reward_ids and skips claimed', async () => {
    const reports = [];
    const bridge = { reportActivities: json => reports.push(JSON.parse(json)) };
    const reportBody = new W()
        .msg(3, new W().int(1, 501).msg(2, buildItem(1001, 100)).bool(3, true))  // claimed -> skip
        .msg(3, new W().int(1, 502).msg(2, buildItem(1001, 200)).bool(3, false)) // claim!
        .msg(3, new W().int(1, 503).msg(2, buildItem(1001, 300)).bool(3, false)); // claim!

    const env = scenario({
        List: ({ m }) => PBQ.num(m, 1) === 1
            ? new W().msg(1, actGroup({ id: 9300, type: 1, name: '年度报告组' }, [
                actChild({ id: 9301, type: 37, name: '农场年度报告' }, 134, reportBody)
            ])).finish()
            : EMPTY,
        Operate: () => EMPTY
    }, { welfare: { ...WELFARE_OFF, autoActivity: true }, activityMonitor: true }, { bridge });

    const summary = await env.run();
    const ops = findCalls(env.calls, 'Operate').map(parseOperate);
    assert.deepStrictEqual(
        ops.map(o => [o.activityId, o.cmd, o.payloadTag, PBQ.num(o.payload, 1)]),
        [
            [9301, 124, 237, 502],
            [9301, 124, 237, 503]
        ]
    );
    assert.strictEqual(summary.activityClaimed, 2);
    assert.strictEqual(reports[0][0].bodyTag, 134);
    assert.strictEqual(reports[0][0].bodyName, 'report');
    assert.strictEqual(reports[0][0].supported, true);
});

test('PetTravel: claims initial item, settle, letters, dispatches idle non-guarding dog with bag food+toy, and claims cardbook progress rewards', async () => {
    const nowSec = Math.floor(Date.now() / 1000);
    function travelSummaryProto({ initialPending = false, pendingSettle = false, phaseEntries = [], fatigueEntries = [], items = [], goods = [], letters = [], travelEndSec = 0 } = {}) {
        const ts = new W();
        for (const [k, v] of fatigueEntries) ts.msg(1, new W().int(1, k).int(2, v));
        for (const [k, v] of phaseEntries) ts.msg(2, new W().int(1, k).int(2, v));
        if (travelEndSec) ts.int(6, travelEndSec);
        const w = new W().msg(2, ts);
        if (pendingSettle) w.msg(5, new W().msg(4, new W().int(1, 1)));
        for (const [id, cnt] of items) w.msg(7, buildItem(id, cnt));
        for (const g of goods) {
            w.msg(8, new W().int(1, g.goodsId).int(2, g.boughtNum || 0).int(3, g.price)
                .int(4, g.limitCount || 0).bool(5, g.unlocked !== false).int(6, g.itemId).int(7, 1));
        }
        for (const uid of letters) w.msg(9, new W().int(1, uid).int(2, 10));
        if (initialPending) w.msg(10, new W().bool(1, true));
        return w;
    }

    const afterInitial = travelSummaryProto({
        pendingSettle: true,
        phaseEntries: [[202, 3]],
        items: [[7001, 2], [7002, 1], [8001, 1]],
        goods: [
            { goodsId: 1, itemId: 7001, price: 500 },
            { goodsId: 2, itemId: 7002, price: 200 }
        ],
        letters: [901, 902]
    });
    const afterSettle = travelSummaryProto({
        pendingSettle: false,
        phaseEntries: [[202, 0]],
        fatigueEntries: [[201, nowSec - 10], [202, nowSec + 3600], [203, 0]],
        items: [[7001, 2], [7002, 1], [8001, 1]],
        goods: [
            { goodsId: 1, itemId: 7001, price: 500 },
            { goodsId: 2, itemId: 7002, price: 200 }
        ],
        letters: [901, 902]
    });

    const env = scenario({
        GetTravelInfo: () => new W().msg(1, travelSummaryProto({ initialPending: true })).finish(),
        ClaimInitialItem: () => new W().msg(1, afterInitial).finish(),
        ClaimSettle: () => new W().msg(1, afterSettle).finish(),
        ClaimLetter: () => EMPTY,
        GetDogInfo: () => new W()
            .msg(1, new W().int(1, 201).bool(6, true).bool(7, true))  // guarding dog (deployed=201) -> skip
            .msg(1, new W().int(1, 202).bool(6, true).bool(7, true))  // fatigued -> skip
            .msg(1, new W().int(1, 203).bool(6, true).bool(7, true))  // idle non-guarding -> PICK!
            .int(2, 201)
            .finish(),
        PlaceItem: () => EMPTY,
        GetCardBook: () => new W()
            .msg(1, new W().int(1, 5001).int(2, 1))
            .msg(1, new W().int(1, 5002).int(2, 2))
            .msg(2, new W().int(1, 1).intList(2, [601])) // 601 already claimed
            .finish(),
        ClaimBookProgressReward: () => new W().msg(2, new W().int(1, 1).intList(2, [601, 602])).finish()
    }, { farm: { ...FARM_OFF, petTravel: true } });

    exposeTables(env, {
        TravelFood: { configs: [{ food_id: 7001 }, { food_id: 7002 }] },
        TravelToy: { configs: [{ toy_id: 8001 }] },
        Card: { configs: [{ id: 5001, book_id: 1 }, { id: 5002, book_id: 1 }, { id: 5003, book_id: 1 }] },
        BookProgressReward: {
            configs: [
                { id: 601, book_id: 1, required_unique_card_count: 1 }, // already claimed
                { id: 602, book_id: 1, required_unique_card_count: 2 }, // claimable!
                { id: 603, book_id: 1, required_unique_card_count: 3 }  // not reached
            ]
        }
    });

    const summary = await env.run();
    assert.strictEqual(findCalls(env.calls, 'ClaimInitialItem').length, 1);
    assert.strictEqual(findCalls(env.calls, 'ClaimSettle').length, 1);
    assert.deepStrictEqual(findCalls(env.calls, 'ClaimLetter').map(c => PBQ.num(c.m, 1)), [901, 902]);
    assert.strictEqual(findCalls(env.calls, 'BuyGoods').length, 0, 'bag already has food, must not buy');

    const [place] = findCalls(env.calls, 'PlaceItem');
    assert.ok(place, 'should dispatch idle dog via PlaceItem');
    assert.strictEqual(place.service, 'gamepb.travelpb.TravelService');
    assert.strictEqual(PBQ.num(place.m, 3), 203, 'must pick idle non-guarding non-fatigued dog 203');
    const foods = PBQ.subs(place.m, 1);
    assert.strictEqual(foods.length, 1);
    assert.strictEqual(PBQ.num(foods[0], 1), 7002, 'should prefer cheapest owned food 7002');
    assert.strictEqual(PBQ.num(foods[0], 2), 1);
    const toys = PBQ.subs(place.m, 2);
    assert.strictEqual(toys.length, 1);
    assert.strictEqual(PBQ.num(toys[0], 1), 8001);
    assert.strictEqual(PBQ.num(toys[0], 2), 1);

    const cbClaims = findCalls(env.calls, 'ClaimBookProgressReward');
    assert.strictEqual(cbClaims.length, 1);
    assert.strictEqual(cbClaims[0].service, 'gamepb.cardbookpb.CardBookService');
    assert.strictEqual(PBQ.num(cbClaims[0].m, 1), 602);
    assert.strictEqual(PBQ.num(cbClaims[0].m, 2), 1);
    assert.strictEqual(summary.petTravelOps, 6);
    assert.match(env.api.__internals.state.lastSummary, /宠物出游6/);
});

test('PetTravel: auto-buys GOLD-only food when bag empty, strictly skips diamond/coupon/unknown-currency food, and skips dispatch while traveling or guarding-only', async () => {
    const nowSec = Math.floor(Date.now() / 1000);
    // 1) Bag empty -> buys gold food 12 (price_id=1001), ignores cheaper diamond food 10 (1004) & coupon food 11 (1002) & unknown 13
    const envBuy = scenario({
        GetTravelInfo: () => new W().msg(1, new W()
            .msg(2, new W())
            .msg(8, new W().int(1, 10).int(3, 5).bool(5, true).int(6, 7010).int(7, 1))   // diamond -> skip
            .msg(8, new W().int(1, 11).int(3, 10).bool(5, true).int(6, 7011).int(7, 1))  // coupon -> skip
            .msg(8, new W().int(1, 12).int(3, 300).bool(5, true).int(6, 7012).int(7, 1)) // GOLD -> BUY!
            .msg(8, new W().int(1, 13).int(3, 1).bool(5, true).int(6, 7013).int(7, 1))   // unknown currency -> skip
            .msg(8, new W().int(1, 14).int(3, 100).bool(5, false).int(6, 7014).int(7, 1)) // locked -> skip
        ).finish(),
        GetDogInfo: () => new W().msg(1, new W().int(1, 301).bool(6, true).bool(7, true)).int(2, 0).finish(),
        BuyGoods: () => new W().msg(1, new W().msg(2, new W()).msg(7, buildItem(7012, 1))).finish(),
        PlaceItem: () => EMPTY,
        GetCardBook: () => EMPTY
    }, { farm: { ...FARM_OFF, petTravel: true } });

    exposeTables(envBuy, {
        TravelFood: { configs: [{ food_id: 7010 }, { food_id: 7011 }, { food_id: 7012 }, { food_id: 7013 }, { food_id: 7014 }] },
        Goods: {
            configs: [
                { id: 10, price_id: 1004 },
                { id: 11, price_id: 1002 },
                { id: 12, price_id: 1001 },
                { id: 14, price_id: 1001 }
            ]
        }
    });

    await envBuy.run();
    const buys = findCalls(envBuy.calls, 'BuyGoods');
    assert.strictEqual(buys.length, 1);
    assert.strictEqual(buys[0].service, 'gamepb.travelpb.TravelService');
    assert.strictEqual(PBQ.num(buys[0].m, 1), 12);
    assert.strictEqual(PBQ.num(buys[0].m, 2), 1);
    const [place] = findCalls(envBuy.calls, 'PlaceItem');
    assert.strictEqual(PBQ.num(place.m, 3), 301);
    assert.strictEqual(PBQ.num(PBQ.subs(place.m, 1)[0], 1), 7012);

    // 2) Dog already traveling (phase=2) -> must NOT call GetDogInfo / BuyGoods / PlaceItem
    const envBusy = scenario({
        GetTravelInfo: () => new W().msg(1, new W()
            .msg(2, new W().msg(2, new W().int(1, 301).int(2, 2)).int(6, nowSec + 1800))
        ).finish(),
        GetCardBook: () => EMPTY
    }, { farm: { ...FARM_OFF, petTravel: true } });
    await envBusy.run();
    assert.strictEqual(findCalls(envBusy.calls, 'GetDogInfo').length, 0);
    assert.strictEqual(findCalls(envBusy.calls, 'PlaceItem').length, 0);

    // 3) Only guarding dog exists -> must NOT withdraw guarding dog or dispatch
    const envGuard = scenario({
        GetTravelInfo: () => new W().msg(1, new W().msg(2, new W()).msg(7, buildItem(7012, 1))).finish(),
        GetDogInfo: () => new W().msg(1, new W().int(1, 301).bool(6, true).bool(7, true)).int(2, 301).finish(),
        GetCardBook: () => EMPTY
    }, { farm: { ...FARM_OFF, petTravel: true } });
    exposeTables(envGuard, { TravelFood: { configs: [{ food_id: 7012 }] } });
    await envGuard.run();
    assert.strictEqual(findCalls(envGuard.calls, 'PlaceItem').length, 0);
    assert.strictEqual(findCalls(envGuard.calls, 'WithdrawDog').length, 0);
});

test('Fruit Sell Dec-29: aggregates duplicate harvested IDs, resolves real Bag uid, skips locked and non-sellable drops', async () => {
    const env = scenario({
        AllLands: () => new W().msg(1, buildLand(1, true, buildPlant(6, 0, [], []))).finish(),
        Harvest: () => new W()
            .msg(2, buildItem(40172, 1000))
            .msg(2, buildItem(40172, 1000))
            .msg(2, buildItem(40172, 16000))
            .msg(2, buildItem(1001, 500))  // gold currency -> skip
            .msg(2, buildItem(20101, 2))   // seed (type=5) -> skip
            .msg(2, buildItem(99999, 1))   // unknown event token -> skip
            .msg(2, buildItem(40180, 10))  // locked in bag -> skip
            .finish(),
        Bag: () => new W().msg(1, new W()
            .msg(1, new W().int(1, 40172).int(2, 20000).int(6, 77001).bool(9, false))
            .msg(1, new W().int(1, 40180).int(2, 10).int(6, 77002).bool(9, true))
        ).finish(),
        Sell: () => new W().msg(1, buildItem(40172, 18000)).msg(2, buildItem(1001, 90000)).finish()
    }, { farm: { ...FARM_OFF, harvest: true, sell: true } });

    exposeTables(env, {
        ItemInfo: {
            configs: [
                { id: 40172, type: 6, price: 5 },
                { id: 40180, type: 6, price: 5 },
                { id: 1001, type: 1, price: 0 },
                { id: 20101, type: 5, price: 10 }
            ]
        }
    });

    const summary = await env.run();
    const [sell] = findCalls(env.calls, 'Sell');
    assert.ok(sell, 'should call ItemService.Sell');
    const items = PBQ.subs(sell.m, 1);
    assert.strictEqual(items.length, 1, 'duplicate 40172 entries must be aggregated into 1 item');
    assert.strictEqual(PBQ.num(items[0], 1), 40172);
    assert.strictEqual(PBQ.num(items[0], 2), 18000);
    assert.strictEqual(PBQ.num(items[0], 6), 77001, 'must include real Bag uid (field 6)');
    assert.strictEqual(summary.sold, 1);
});

test('Pasture Tasks v1.1.4: claims growth(4), daily(5), side(6) across TaskInfo lists + dedupes + claims daily(1) & weekly(2) active chests', async () => {
    const env = scenario({
        TaskInfo: ({ m }) => {
            assert.strictEqual(PBQ.num(m, 1), 2, 'should query global_scene_id=2');
            const ti = new W()
                .msg(1, buildTask(401, 4, 1, 1, false, true))   // growth_tasks: claimable
                .msg(1, buildTask(402, 4, 0, 1, false, true))   // growth_tasks: incomplete -> skip
                .msg(2, buildTask(501, 5, 3, 3, false, true))   // daily_tasks: claimable
                .msg(2, buildTask(502, 5, 3, 3, true, true))    // daily_tasks: already claimed -> skip
                .msg(2, buildTask(503, 5, 3, 3, false, false))  // daily_tasks: locked -> skip
                .msg(3, buildTask(601, 6, 2, 2, false, true))   // tasks: side quest claimable
                .msg(3, buildTask(501, 5, 3, 3, false, true))   // duplicate id=501 -> must be deduped
                .msg(3, buildTask(201, 2, 1, 1, false, true))   // farm task_type=2 -> skip in ranch
                .msg(4, buildActive(1, 80, [
                    { pointId: 11, need: 40, status: 1 },
                    { pointId: 12, need: 80, status: 1 },
                    { pointId: 13, need: 100, status: 1 },      // progress < need -> skip
                    { pointId: 14, need: 20, status: 2 }        // already claimed -> skip
                ]))
                .msg(4, buildActive(2, 200, [
                    { pointId: 21, need: 150, status: 1 },
                    { pointId: 22, need: 300, status: 1 }       // progress < need -> skip
                ]))
                .msg(4, buildActive(9, 999, [{ pointId: 99, need: 1, status: 1 }])); // unknown active type -> skip
            return new W().msg(1, ti.finish()).finish();
        },
        BatchClaimTaskReward: () => EMPTY,
        ClaimDailyReward: () => EMPTY
    }, { ranch: { ...RANCH_OFF, enabled: true, dailyTask: true } });

    const summary = await env.run();
    const [batch] = findCalls(env.calls, 'BatchClaimTaskReward');
    assert.ok(batch, 'should batch claim ranch tasks');
    assert.deepStrictEqual(PBQ.ints(batch.m, 1), [401, 501, 601], 'claims growth(4), daily(5), side(6) without duplicates');
    assert.strictEqual(summary.ranchTasks, 3);

    const chests = findCalls(env.calls, 'ClaimDailyReward');
    assert.strictEqual(chests.length, 2, 'claims daily(1) and weekly(2) active chests separately');
    assert.strictEqual(PBQ.num(chests[0].m, 1), 1);
    assert.deepStrictEqual(PBQ.ints(chests[0].m, 2), [11, 12]);
    assert.strictEqual(PBQ.num(chests[1].m, 1), 2);
    assert.deepStrictEqual(PBQ.ints(chests[1].m, 2), [21]);
    assert.strictEqual(summary.activeChests, 3);
    assert.strictEqual(env.api.__internals.state.tripped, false);

    // Non-fatal handling when ranch ClaimDailyReward rejects
    const envReject = scenario({
        TaskInfo: () => new W().msg(1, new W()
            .msg(4, buildActive(1, 100, [{ pointId: 11, need: 50, status: 1 }]))
            .finish()).finish(),
        ClaimDailyReward: () => ({ code: 10001, body: EMPTY, message: 'not supported in ranch' })
    }, { ranch: { ...RANCH_OFF, enabled: true, dailyTask: true } });
    const rejSummary = await envReject.run();
    assert.strictEqual(rejSummary.activeChests, 0);
    assert.strictEqual(envReject.api.__internals.state.consecutiveErrors, 0);
    assert.strictEqual(envReject.api.__internals.state.tripped, false);
});

test('Pasture Facility Upgrade v1.1.4: completes ready/expired upgrades & regions, refreshes AllCells, starts safe gold/material upgrades, skips diamond/coupon/max/unmet/busy, never speeds up', async () => {
    const nowSec = Math.floor(TEST_NOW / 1000);
    let allCellsCalls = 0;

    function buildFacility(instId, fid, level, { state = 1, upgradeState = 0, upgradeEndTime = 0 } = {}) {
        return new W().int(1, instId).int(2, fid).int(3, 6).int(7, level)
            .int(12, state).int(13, upgradeState).int(14, upgradeEndTime);
    }
    function buildCell(cellId, status, regionId, unlockEndTime = 0) {
        return new W().int(1, cellId).int(4, status).int(6, regionId).int(10, unlockEndTime);
    }

    const env = scenario({
        AllCells: () => {
            allCellsCalls++;
            if (allCellsCalls === 1) {
                return new W()
                    .msg(3, buildCell(1, 8, 101, 0))                  // PENDING_CONFIRM -> complete region 101
                    .msg(3, buildCell(2, 8, 101, 0))                  // duplicate region 101 -> dedupe
                    .msg(3, buildCell(3, 7, 102, nowSec - 10))        // UNLOCKING expired -> complete region 102
                    .msg(3, buildCell(4, 7, 103, nowSec + 600))       // UNLOCKING still counting -> skip
                    .msg(4, buildFacility(1001, 2001, 1, { upgradeState: 2 }))                        // READY -> CompleteBuildingUpgrade
                    .msg(4, buildFacility(1002, 2001, 1, { upgradeState: 1, upgradeEndTime: nowSec - 5 })) // WAITING expired -> CompleteBuildingUpgrade
                    .msg(4, buildFacility(1003, 2001, 1, { upgradeState: 1, upgradeEndTime: nowSec + 300 })) // WAITING active -> skip
                    .msg(5, new W().int(1, 1004).int(2, 2001).int(3, 1).int(5, 2))                    // building_item READY -> CompleteBuildingUpgrade
                    .finish();
            }
            // Refreshed AllCells after completions
            return new W()
                .msg(4, buildFacility(1001, 2002, 2, { upgradeState: 0 })) // upgraded to Lv.2 -> max level (no next_facility_id) -> skip
                .msg(4, buildFacility(2001, 3001, 1, { upgradeState: 0 })) // eligible gold+material upgrade -> UpgradeBuilding
                .msg(4, buildFacility(2002, 3101, 1, { upgradeState: 0 })) // costs diamond (1004) -> STRICTLY SKIP
                .msg(4, buildFacility(2003, 3201, 1, { upgradeState: 0 })) // costs coupon (1002) -> STRICTLY SKIP
                .msg(4, buildFacility(2004, 3301, 1, { upgradeState: 0 })) // requires farm level 50 (self=30) -> SKIP
                .msg(4, buildFacility(2005, 3401, 1, { upgradeState: 0 })) // requires ranch level 10 (self=5) -> SKIP
                .msg(4, buildFacility(2006, 3001, 1, { upgradeState: 1, upgradeEndTime: nowSec + 500 })) // busy upgrading -> SKIP
                .msg(4, buildFacility(2007, 3001, 1, { state: 2, upgradeState: 0 })) // virtual unbuilt -> SKIP
                .msg(4, buildFacility(2008, 3001, 1, { upgradeState: 0 })) // eligible -> server rejects -> non-fatal
                .finish();
        },
        CompleteBuildingUpgrade: () => EMPTY,
        CompleteRegionUnlock: () => EMPTY,
        UpgradeBuilding: ({ m }) => {
            const instId = PBQ.num(m, 1);
            if (instId === 2008) {
                return { code: 20001, body: EMPTY, message: 'upgrade slot busy' };
            }
            return new W().msg(1, new W().int(1, instId).int(2, 1).int(3, nowSec + 120)).finish();
        }
    }, { ranch: { ...RANCH_OFF, enabled: true, upgrade: true } }, fakeClock().sandbox);

    defineAndRun({ system: env.sandbox.System }, 'chunks:///_virtual/GlobalData.ts', exp => {
        exp('GlobalData', { selfModel: { gid: HOST_GID, level: 30, bigFarmLevel: 5 } });
    });
    exposeTables(env, {
        MCFacilityConfig: {
            configs: [
                { facility_id: 2001, name: '鸡舍', level: 1, next_facility_id: 2002 },
                { facility_id: 2002, name: '鸡舍', level: 2, next_facility_id: 0 },
                { facility_id: 3001, name: '牛棚', level: 1, next_facility_id: 3002 },
                { facility_id: 3002, name: '牛棚', level: 2, next_facility_id: 0, upgrade_cost: '1001:5000;50001:10', upgrade_conditions: '1:25;2:5', upgrade_secs: 120 },
                { facility_id: 3101, name: '钻棚', level: 1, next_facility_id: 3102 },
                { facility_id: 3102, name: '钻棚', level: 2, next_facility_id: 0, upgrade_cost: '1001:100;1004:50', upgrade_conditions: '' },
                { facility_id: 3201, name: '券棚', level: 1, next_facility_id: 3202 },
                { facility_id: 3202, name: '券棚', level: 2, next_facility_id: 0, upgrade_cost: '1002:20', upgrade_conditions: '' },
                { facility_id: 3301, name: '高农棚', level: 1, next_facility_id: 3302 },
                { facility_id: 3302, name: '高农棚', level: 2, next_facility_id: 0, upgrade_cost: '1001:100', upgrade_conditions: '1:50' },
                { facility_id: 3401, name: '高牧棚', level: 1, next_facility_id: 3402 },
                { facility_id: 3402, name: '高牧棚', level: 2, next_facility_id: 0, upgrade_cost: '1001:100', upgrade_conditions: '2:10' }
            ]
        }
    });

    const summary = await env.run();
    assert.strictEqual(allCellsCalls, 2, 'should refresh AllCells once after completions');

    const compB = findCalls(env.calls, 'CompleteBuildingUpgrade');
    assert.deepStrictEqual(compB.map(c => PBQ.num(c.m, 1)), [1001, 1002, 1004]);
    assert.ok(compB.every(c => c.service === 'gamepb.homesteadpb.HomesteadService'));

    const compR = findCalls(env.calls, 'CompleteRegionUnlock');
    assert.deepStrictEqual(compR.map(c => PBQ.num(c.m, 1)), [101, 102]);
    assert.ok(compR.every(c => c.service === 'gamepb.homesteadpb.HomesteadService'));

    const upgs = findCalls(env.calls, 'UpgradeBuilding');
    assert.deepStrictEqual(upgs.map(c => PBQ.num(c.m, 1)), [2001, 2008], 'only eligible non-diamond/coupon idle facilities');
    assert.strictEqual(findCalls(env.calls, 'SpeedUpBuildingUpgrade').length, 0, 'must NEVER speed up building upgrades');
    assert.strictEqual(findCalls(env.calls, 'SpeedUpRegionUnlock').length, 0, 'must NEVER speed up region unlocks');

    // 3 building completions + 2 region completions + 1 succeeded UpgradeBuilding (2008 rejected) = 6
    assert.strictEqual(summary.ranchUpgraded, 6);
    assert.match(env.api.__internals.state.lastSummary, /设施升级6/);
    assert.strictEqual(env.api.__internals.state.consecutiveErrors, 0, 'business reject must not increment breaker');
    assert.strictEqual(env.api.__internals.state.tripped, false);

    // Without MCFacilityConfig, must skip starting new UpgradeBuilding calls (never upgrade blindly!)
    const envNoCfg = scenario({
        AllCells: () => new W().msg(4, buildFacility(3001, 3001, 1, { upgradeState: 0 })).finish(),
        UpgradeBuilding: () => EMPTY
    }, { ranch: { ...RANCH_OFF, enabled: true, upgrade: true } });
    const noCfgSummary = await envNoCfg.run();
    assert.strictEqual(noCfgSummary.ranchUpgraded, 0);
    assert.strictEqual(findCalls(envNoCfg.calls, 'UpgradeBuilding').length, 0, 'must not upgrade blindly when MCFacilityConfig is unavailable');
});

(async () => {
    let pass = 0, fail = 0;
    for (const t of results) {
        try {
            await t.fn();
            pass++;
            console.log('  ✓ ' + t.name);
        } catch (e) {
            fail++;
            console.log('  ✗ ' + t.name);
            console.log('    ' + (e && e.stack ? e.stack.split('\n').slice(0, 6).join('\n    ') : e));
        }
    }
    console.log('\n结果：' + pass + ' 通过 / ' + fail + ' 失败 / 共 ' + results.length);
    process.exit(fail === 0 ? 0 : 1);
})();
