package com.bx.imserver.netty;

public interface IMServer {

    boolean isReady();

    void start();

    /**
     * 关闭监听端口,不再接受新连接,已建立的连接不受影响
     */
    void stopAccept();

    void stop();
}
