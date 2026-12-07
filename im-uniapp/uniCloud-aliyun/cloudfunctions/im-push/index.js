'use strict';
/**
 * im-platform 离线推送云函数（uni-push 2.0）
 *
 * 部署：HBuilderX 右键 uniCloud-aliyun 关联服务空间 -> 右键本目录"上传部署"，
 * 再到 uniCloud 控制台 -> 云函数 -> im-push -> 云函数URL化，配置访问路径，得到的地址填到后端 im.push.url。
 * 环境变量：在控制台为云函数配置 IM_PUSH_SECRET（与后端 im.push.secret 一致）。
 *
 * 请求格式（后端 UniPushClient 发送）：
 *   header  X-Im-Timestamp: 毫秒时间戳
 *           X-Im-Sign: HMAC-SHA256(secret, timestamp + "\n" + body) 的十六进制
 *   body    {"cids":[...],"title":"","content":"","payload":{},"requestId":""}
 */
const crypto = require('crypto');

// 与 manifest.json 中的 appid 一致
const APP_ID = '__UNI__69DD57A';
// 时间戳允许的偏差，超出视为重放
const MAX_SKEW_MS = 5 * 60 * 1000;

function reply(statusCode, data) {
	return {
		mpserverlessComposedResponse: true,
		statusCode,
		headers: { 'content-type': 'application/json' },
		body: JSON.stringify(data)
	};
}

function header(headers, name) {
	if (!headers) {
		return '';
	}
	return headers[name] || headers[name.toLowerCase()] || '';
}

function verify(body, timestamp, sign, secret) {
	if (!secret || !timestamp || !sign) {
		return false;
	}
	if (Math.abs(Date.now() - Number(timestamp)) > MAX_SKEW_MS) {
		return false;
	}
	const expected = crypto.createHmac('sha256', secret).update(timestamp + '\n' + body).digest('hex');
	const a = Buffer.from(expected);
	const b = Buffer.from(String(sign));
	return a.length === b.length && crypto.timingSafeEqual(a, b);
}

exports.main = async (event) => {
	let body = event.body || '';
	if (event.isBase64Encoded) {
		body = Buffer.from(body, 'base64').toString('utf8');
	}
	const secret = process.env.IM_PUSH_SECRET;
	if (!verify(body, header(event.headers, 'x-im-timestamp'), header(event.headers, 'x-im-sign'), secret)) {
		return reply(401, { code: 401, msg: 'invalid sign' });
	}
	let req;
	try {
		req = JSON.parse(body);
	} catch (e) {
		return reply(400, { code: 400, msg: 'invalid body' });
	}
	if (!Array.isArray(req.cids) || req.cids.length === 0) {
		return reply(400, { code: 400, msg: 'cids required' });
	}
	const uniPush = uniCloud.getPushManager({ appId: APP_ID });
	try {
		const res = await uniPush.sendMessage({
			push_clientid: req.cids.slice(0, 500),
			title: req.title || '新消息',
			content: req.content || '您收到一条新消息',
			payload: req.payload || {},
			// 重复的 request_id 会被 uni-push 丢弃，用作推送幂等
			request_id: req.requestId,
			force_notification: true,
			// 设备离线时消息在个推侧保留 24 小时，上线后补发
			settings: { ttl: 24 * 3600 * 1000 }
		});
		return reply(200, { code: 200, data: res });
	} catch (e) {
		console.error('uni-push 推送失败', e);
		return reply(500, { code: 500, msg: e.message });
	}
};
