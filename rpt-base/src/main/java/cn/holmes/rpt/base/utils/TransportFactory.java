package cn.holmes.rpt.base.utils;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 传输层工厂：在 Linux 环境下若 Epoll 可用则启用 Epoll，否则回退 NIO。
 */
public final class TransportFactory {

    private static final Logger logger = LoggerFactory.getLogger(TransportFactory.class);

    private static final Transport NIO = new Transport(
        NioIoHandler.newFactory(),
        NioServerSocketChannel.class,
        NioSocketChannel.class,
        NioDatagramChannel.class
    );

    private static final Transport ACTIVE = detectTransport();

    private TransportFactory() {
    }

    public static boolean isEpoll() {
        return ACTIVE != NIO;
    }

    public static EventLoopGroup newEventLoopGroup() {
        return newEventLoopGroup(0);
    }

    public static EventLoopGroup newEventLoopGroup(int threads) {
        return new MultiThreadIoEventLoopGroup(threads, ACTIVE.handlerFactory);
    }

    public static Class<? extends ServerChannel> serverSocketChannelClass() {
        return ACTIVE.serverChannelClass;
    }

    public static Class<? extends SocketChannel> socketChannelClass() {
        return ACTIVE.socketChannelClass;
    }

    public static Class<? extends DatagramChannel> datagramChannelClass() {
        return ACTIVE.datagramChannelClass;
    }

    private static Transport detectTransport() {
        try {
            if (Epoll.isAvailable()) {
                logger.info("[transport] native epoll transport enabled");
                return new Transport(
                    EpollIoHandler.newFactory(),
                    EpollServerSocketChannel.class,
                    EpollSocketChannel.class,
                    EpollDatagramChannel.class
                );
            }
        } catch (Throwable ignored) {
            // 非 Linux 环境或本地库加载失败时回退 NIO
        }
        return NIO;
    }

    private static final class Transport {
        final IoHandlerFactory handlerFactory;
        final Class<? extends ServerChannel> serverChannelClass;
        final Class<? extends SocketChannel> socketChannelClass;
        final Class<? extends DatagramChannel> datagramChannelClass;

        Transport(IoHandlerFactory handlerFactory,
                  Class<? extends ServerChannel> serverChannelClass,
                  Class<? extends SocketChannel> socketChannelClass,
                  Class<? extends DatagramChannel> datagramChannelClass) {
            this.handlerFactory = handlerFactory;
            this.serverChannelClass = serverChannelClass;
            this.socketChannelClass = socketChannelClass;
            this.datagramChannelClass = datagramChannelClass;
        }
    }
}
