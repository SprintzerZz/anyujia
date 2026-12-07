# 部署与优雅下线

## 目录
- `docker/Dockerfile`:im-server / im-platform 通用镜像,`--build-arg MODULE=` 指定模块
- `k8s/im-server.yaml`、`k8s/im-platform.yaml`:Deployment + Service,含探针、preStop、`terminationGracePeriodSeconds: 60`
- `k8s/ingress.yaml`:ingress-nginx 的 WebSocket 与 HTTP 入口
- `nginx/im.conf`:非 K8s 部署的 nginx 示例

## im-server 下线流程
各层分工:K8s 负责摘流量和发信号,Ingress/nginx 负责不再转发新握手,im-server 负责处理已建立的长连接。

1. Pod 进入 Terminating,从 Endpoints 摘除;`preStop` 等待 10 秒,让 Ingress 和 kube-proxy 同步
2. 收到 SIGTERM,`GracefulShutdown`(SmartLifecycle,最先停止)开始执行:
   - `/health/ready` 返回 503
   - 关闭 8878 监听端口,不再接受新连接
   - 给已登录连接推送 `cmd=6` 重连通知,携带 `maxDelayMs`;客户端在该窗口内随机延迟后断开并重连到其他节点,重连成功后拉取离线消息
   - 最多等待 `im.shutdown.await-ms`,之后分批强制断开剩余连接(兼容不认识 cmd=6 的旧客户端)
   - 排空期间 Kafka 消费者仍在运行,还连在本节点的用户照常收消息;断开连接产生的下线事件也能正常投递
3. 停止 Kafka 消费者,投递线程发完剩余消息,Netty 线程组退出

im-platform 使用 Spring Boot 自带的 `server.shutdown: graceful`,探针在独立的 8889 端口(`/actuator/health/readiness`、`/actuator/health/liveness`)。

## 参数(im-server 环境变量)
| 变量 | 默认 | 说明 |
|---|---|---|
| `IM_HEALTH_PORT` | 8880 | 探针端口 |
| `IM_SHUTDOWN_RECONNECT_WINDOW_MS` | 10000 | 客户端打散重连的窗口 |
| `IM_SHUTDOWN_AWAIT_MS` | 15000 | 等待客户端自行断开的上限,需大于窗口 |
| `IM_SHUTDOWN_UNREADY_WAIT_MS` | 0 | 先置为未就绪再等待的时长,K8s 下由 preStop 负责,保持 0 |

调整时保证:preStop 等待 + unready-wait + await + 强制断开 + 约 20 秒(消费者和投递线程停止)< `terminationGracePeriodSeconds`。

## 本地验证
1. 启动 im-server,用两个客户端登录
2. `curl http://localhost:8880/health/ready` 返回 `UP`
3. 对 im-server 进程发送 SIGTERM(Linux `kill <pid>`;Windows 下 IDE 的 Stop 按钮或 `Ctrl+C`)
4. 日志依次出现"开始优雅下线""停止监听""已通知N个客户端重连""优雅下线完成";客户端在 10 秒内自动重连
