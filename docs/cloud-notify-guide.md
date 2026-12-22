# 云端定时推送自建指南

模块本身不提供代管服务器，但预留了标准的云端推送接口。把自己的推送服务接上后，**模块不用常驻后台、也不依赖系统闹钟**，到点由云端发消息到手机；配合模块的「后台静默巡检」和「外部推送兼容」，还能在收到提醒时自动完成下一轮巡检。

## 原理一句话

1. 农场巡检完，模块把“下次几点成熟”发给你的云端服务。
2. 云端服务定好闹钟，到点自动调用你常用的推送软件（如 **ntfy / Bark / 飞书 / 钉钉 / 自定义 Webhook**）发通知到手机。
3. 你可以只用来收提醒，也可以让模块监听这条通知自动后台巡检。

---

## 推荐方案：Cloudflare Workers 免费自建（约 5 分钟）

Cloudflare 免费套餐支持 SQLite Durable Object 定时闹钟，零服务器成本、不用维护机器。

### 第 1 步：准备一个能收通知的推送地址

任选一个顺手的工具拿到推送 URL：

- **ntfy**（Android / iOS 通用，最简单）：在手机装 ntfy，订阅一个随机不易被猜到的主题名，推送地址就是 `https://ntfy.sh/你的随机主题名`。
- **Bark**（iOS / 兼容端）：直接复制 App 里的推送链接，例如 `https://api.day.app/你的Key`。
- **飞书 / 钉钉 / 企业微信 / 自建中枢**：复制对应机器人的 Webhook 地址即可。

### 第 2 步：准备两份部署文件

新建一个空目录，放入以下两个文件：

**1. `wrangler.jsonc`**

```jsonc
{
  "name": "qq-farm-notify",
  "main": "worker.js",
  "compatibility_date": "2025-11-01",
  "durable_objects": {
    "bindings": [{ "name": "SCHEDULER", "class_name": "FarmScheduler" }]
  },
  "migrations": [{ "tag": "v1", "new_sqlite_classes": ["FarmScheduler"] }]
}
```

**2. `worker.js`**

```js
import { DurableObject } from 'cloudflare:workers';

const json = (data, status = 200) =>
  new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' },
  });

async function sendPush(env, title, body) {
  const url = (env.PUSH_URL || '').trim();
  if (!url) throw new Error('未配置 PUSH_URL');
  const type = (env.PUSH_TYPE || '').trim().toLowerCase();

  // 1) Bark
  if (type === 'bark' || (!type && url.includes('api.day.app'))) {
    const res = await fetch(`${url.replace(/\/+$/, '')}/${encodeURIComponent(title)}/${encodeURIComponent(body)}`);
    if (!res.ok) throw new Error(`Bark HTTP ${res.status}`);
    return;
  }
  // 2) ntfy（用 JSON 根路径发送，原生支持中文标题）
  if (type === 'ntfy' || (!type && url.includes('ntfy.sh'))) {
    const u = new URL(url);
    const topic = u.pathname.replace(/^\/+|\/+$/g, '');
    const res = topic
      ? await fetch(`${u.origin}/`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json; charset=utf-8' },
          body: JSON.stringify({ topic, title, message: body, priority: 4 }),
        })
      : await fetch(url, { method: 'POST', body: `${title}\n${body}` });
    if (!res.ok) throw new Error(`ntfy HTTP ${res.status}`);
    return;
  }
  // 3) 通用 JSON Webhook（适配自建中枢 / 机器人等）
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json; charset=utf-8' },
    body: JSON.stringify({ title, body, text: `${title}\n${body}` }),
  });
  if (!res.ok) throw new Error(`Webhook HTTP ${res.status}`);
}

export class FarmScheduler extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.env = env;
    this.storage = ctx.storage;
  }

  async fetch(request) {
    const path = new URL(request.url).pathname;

    // 1) 查询当前云端预约状态
    if (path === '/api/v1/schedule' && request.method === 'GET') {
      const plan = (await this.storage.get('plan')) || {};
      const alarmAt = (await this.storage.getAlarm()) || 0;
      const scheduled = Boolean(plan.enabled && plan.harvest_at > 0 && alarmAt > 0);
      return json({
        ok: true,
        enabled: Boolean(plan.enabled),
        scheduled,
        harvest_at: scheduled ? plan.harvest_at : 0,
        alarm_at: scheduled ? alarmAt : 0,
        reason: scheduled ? (plan.reason || '') : '',
        farm_next_at: plan.farm_next_at || 0,
        ranch_next_at: plan.ranch_next_at || 0,
        updated_at: plan.updated_at || 0,
        last_notified_at: plan.last_notified_at || 0,
      });
    }

    // 2) 保存或取消下次收获闹钟
    if (path === '/api/v1/schedule' && request.method === 'POST') {
      const data = await request.json();
      const prev = (await this.storage.get('plan')) || {};
      const now = Date.now();
      const enabled = Boolean(data.enabled);
      const harvestAt = Number(data.harvest_at) || 0;
      const lead = Math.min(60_000, Math.max(0, Number(data.lead_buffer_ms) || 5000));
      const sameNotified = prev.last_notified_at > 0 && Math.abs(harvestAt - prev.last_notified_at) <= 15_000;
      const pending = enabled && harvestAt > 0 && now - harvestAt <= 86_400_000 && !sameNotified;

      const plan = {
        enabled,
        harvest_at: pending ? harvestAt : 0,
        reason: typeof data.reason === 'string' ? data.reason.slice(0, 200) : '',
        farm_next_at: Number(data.farm_next_at) || 0,
        ranch_next_at: Number(data.ranch_next_at) || 0,
        lead_buffer_ms: lead,
        updated_at: now,
        last_notified_at: prev.last_notified_at || 0,
      };
      await this.storage.put('plan', plan);

      if (!pending) {
        await this.storage.deleteAlarm();
        return json({ ok: true, scheduled: false, alarm_at: 0 });
      }
      const alarmAt = Math.max(harvestAt + lead, now + 1000);
      await this.storage.setAlarm(alarmAt);
      return json({ ok: true, scheduled: true, alarm_at: alarmAt, harvest_at: harvestAt });
    }

    // 3) 立即发送测试推送
    if (path === '/api/v1/test' && request.method === 'POST') {
      await sendPush(this.env, 'QQ农牧场助手 · 测试推送', '云端推送连接正常，到期时将通过此通道提醒。');
      return json({ ok: true });
    }

    return json({ ok: false, error: 'Not found' }, 404);
  }

  async alarm() {
    const plan = (await this.storage.get('plan')) || {};
    if (!plan.enabled || !plan.harvest_at) return;
    const reason = (plan.reason || '').trim();
    const body = reason
      ? `${reason}，点击进入《QQ经典农场》。`
      : '作物或牧场产物已成熟，点击进入《QQ经典农场》。';
    await sendPush(this.env, 'QQ农牧场可收获啦', body);
    await this.storage.put('plan', { ...plan, harvest_at: 0, last_notified_at: plan.harvest_at });
  }
}

export default {
  async fetch(request, env) {
    const token = (env.SYNC_TOKEN || '').trim();
    if (!token) return json({ ok: false, error: '未配置 SYNC_TOKEN' }, 503);
    if (request.headers.get('Authorization') !== `Bearer ${token}`) {
      return json({ ok: false, error: 'Unauthorized' }, 401);
    }
    const stub = env.SCHEDULER.get(env.SCHEDULER.idFromName('default'));
    return stub.fetch(request);
  },
};
```

### 第 3 步：部署并设置密钥

在目录下安装 Wrangler 并登录部署（需要 Node.js 18+）：

```sh
npx wrangler login
npx wrangler deploy
npx wrangler secret put SYNC_TOKEN   # 自己编一串长密码，模块填这一串
npx wrangler secret put PUSH_URL     # 填第 1 步拿到的推送地址
```

> **提示**：国内网络直接访问 `*.workers.dev` 往往较慢或不通，建议在 Cloudflare 控制台 → Workers → **Domains & Routes** 里绑定一个自己的域名（开启 HTTPS）。

### 第 4 步：填进模块并测试

1. 打开「QQ 农牧场助手」→ **到期提醒 → 云端定时推送**。
2. 打开「启用云端定时推送」，填入你的服务器地址（如 `https://farm.example.com`）和 `SYNC_TOKEN`。
3. 点击 **测试云端推送**，手机收到测试通知后点击底部 **保存设置**。
4. 确认云端可用后，可把上面的「本地系统通知」关掉，模块就不再需要后台保活或精确闹钟权限。
5. （可选）如果想“收到云端推送后自动后台巡检”，在 **外部推送兼容** 中打开通用通知监听、填入你的推送 App 包名并授予通知使用权，再开启 **后台静默巡检** 里的自动巡检开关即可。

---

## 自己写后端？只需实现这 3 个接口

如果你已有 VPS、NAS 或其他服务端，只要实现下面 3 个 HTTP 接口（鉴权统一用请求头 `Authorization: Bearer <SYNC_TOKEN>`，模块可兼容填写根地址或带 `/api/v1/schedule` 的地址）：

| 接口 | 作用 | 请求体 / 返回要点 |
| --- | --- | --- |
| `POST /api/v1/schedule` | 同步或取消下次收获时间 | 请求 JSON：`enabled`、`harvest_at`（Unix 毫秒，为 `0` 表示取消）、`reason`、`farm_next_at`、`ranch_next_at`、`lead_buffer_ms`；返回 HTTP 2xx 即可 |
| `GET /api/v1/schedule` | 模块设置页查询当前预约 | 返回 JSON：`{"ok":true,"enabled":true,"scheduled":true,"harvest_at":...,"alarm_at":...,"reason":"...","farm_next_at":...,"ranch_next_at":...,"updated_at":...,"last_notified_at":...}` |
| `POST /api/v1/test` | 设置页点「测试云端推送」 | 请求体 `{}`；服务端立刻推一条测试通知，返回 HTTP 2xx 即可 |

---

## 常见问题

- **测试提示超时或连接失败**：优先检查是不是用了国内被干扰的 `workers.dev` 域名，绑定自己的自定义域名最稳；同时确保服务器支持 HTTPS 且不做 301/302 重定向（模块默认不跟随重定向）。
- **测试返回 `HTTP 401` 或「Token 格式无效」**：`SYNC_TOKEN` 只用可见 ASCII 字符（字母、数字、`-`、`_`），不要包含空格或换行，并确认与服务端设置完全一致。
- **收到推送后想自动触发后台巡检**：通知标题或内容需包含 `QQ农牧场` 或 `QQ经典农场`（上方模板已自带），并在模块「外部推送兼容」中勾选通用通知监听与对应推送 App 包名。
