let accessToken = "";
let messageCallBack = null;
let closeCallBack = null;
let connectCallBack = null;
let isConnect = false; //连接标识 避免重复连接
let rec = null;
let lastConnectTime = new Date(); // 最后一次连接时间
let socketTask = null;
let devId = Math.floor(Math.random() * 1000000)

let connect = (wsurl, token) => {
	accessToken = token;
	if (isConnect) {
		return;
	}
	lastConnectTime = new Date();
	socketTask = uni.connectSocket({
		url: wsurl,
		success: (res) => {},
		fail: (e) => {
			console.log(e);
			console.log("WebSocket连接失败");
			isConnect = false;
			closeCallBack && closeCallBack(e);
		}
	});

	socketTask.onOpen((res) => {
		console.log("WebSocket连接成功");
		isConnect = true;
		// 发送登录命令
		let loginInfo = {
			cmd: 0,
			data: {
				accessToken: accessToken,
				devId: devId
			}
		};
		socketTask.send({
			data: JSON.stringify(loginInfo)
		});
	})

	socketTask.onMessage((res) => {
		let sendInfo = JSON.parse(res.data)
		if (sendInfo.cmd == 0) {
			heartCheck.start()
			connectCallBack && connectCallBack();
			console.log('WebSocket登录成功')
		} else if (sendInfo.cmd == 1) {
			// 重新开启心跳定时
			heartCheck.reset();
		} else if (sendInfo.cmd == 6) {
			scheduleReconnect(sendInfo.data);
		} else {
			// 其他消息转发出去
			console.log("接收到消息", sendInfo);
			messageCallBack && messageCallBack(sendInfo.cmd, sendInfo.data)
		}
	})

	socketTask.onClose((res) => {
		console.log('WebSocket连接关闭')
		isConnect = false;
		closeCallBack && closeCallBack(res);
	})

	socketTask.onError(e => {
		console.log("ws错误:", e)
		close(1006);
		isConnect = false;
		closeCallBack && closeCallBack(e);
	})
}

// 服务端即将下线:随机延迟后主动断开,由 onClose 走正常的重连流程,避免所有客户端在同一时刻重连
let scheduleReconnect = (data) => {
	const maxDelay = (data && data.maxDelayMs) || 5000;
	const task = socketTask;
	setTimeout(() => {
		// 期间连接可能已被服务端断开并重连成功,不能误关新连接
		if (socketTask === task) {
			close(3001);
		}
	}, Math.floor(Math.random() * maxDelay));
}

//定义重连函数
let reconnect = (wsurl, accessToken) => {
	console.log("尝试重新连接");
	if (isConnect) {
		return;
	}
	// 避免过多次过频繁请求重连，1s内最多重连一次
	let timeDiff = new Date().getTime() - lastConnectTime.getTime()
	let delay = timeDiff < 1000 ? 1000 - timeDiff : 0;
	rec && clearTimeout(rec);
	rec = setTimeout(function() {
		connect(wsurl, accessToken);
	}, delay);
};

//设置关闭连接
let close = (code) => {
	// 清掉预约重连，避免退出后仍 connect
	rec && clearTimeout(rec);
	rec = null;
	if (!isConnect) {
		return;
	}
	socketTask.close({
		code: code,
		complete: (res) => {
			isConnect = false;
			console.log("关闭websocket连接");
		},
		fail: (e) => {
			console.log("关闭websocket连接失败", e);
		}
	});
};


// 心跳设置
let heartCheck = {
	timeout: 20000, //每段时间发送一次心跳包 这里设置为20s
	timeoutObj: null, //延时发送消息对象（启动心跳新建这个对象，收到消息后重置对象）
	start: function() {
		if (isConnect) {
			console.log('发送WebSocket心跳')
			let heartBeat = {
				cmd: 1,
				data: {}
			};
			sendMessage(JSON.stringify(heartBeat))
		}
	},
	reset: function() {
		clearTimeout(this.timeoutObj);
		this.timeoutObj = setTimeout(() => heartCheck.start(), this.timeout);
	}
};

let sendMessage = (message) => {
	socketTask.send({ data: message })
}

// 私聊送达回执：攒一小批再上报，减少上行帧数
let ackIds = [];
let ackTimer = null;
const ACK_BATCH_SIZE = 50;
const ACK_DELAY_MS = 200;

let ack = (id) => {
	if (!id) {
		return;
	}
	ackIds.push(id);
	if (ackIds.length >= ACK_BATCH_SIZE) {
		flushAck();
	} else if (!ackTimer) {
		ackTimer = setTimeout(flushAck, ACK_DELAY_MS);
	}
}

let flushAck = () => {
	ackTimer && clearTimeout(ackTimer);
	ackTimer = null;
	const ids = ackIds;
	ackIds = [];
	// 连接已断开时直接丢弃，服务端超时后会补推或走离线推送
	if (!ids.length || !isConnect) {
		return;
	}
	sendMessage(JSON.stringify({ cmd: 7, data: { ids: ids } }));
}

let onConnect = (callback) => {
	connectCallBack = callback;
}


let onMessage = (callback) => {
	messageCallBack = callback;
}


let onClose = (callback) => {
	closeCallBack = callback;
}


// 将方法暴露出去
export {
	connect,
	reconnect,
	close,
	sendMessage,
	ack,
	onConnect,
	onMessage,
	onClose
}
