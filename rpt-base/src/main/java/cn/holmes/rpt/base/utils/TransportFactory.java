package cn.holmes.rpt.base.utils;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.util.function.IntFunction;

/**
 * 传输层工厂：在 Linux 环境下若存在 netty-transport-native-epoll 且可用则启用 Epoll，否则回退 NIO。
 */
public final class TransportFactory {

    private static final Logger logger = LoggerFactory.getLogger(TransportFactory.class);

    private static final Transport NIO = new Transport(
        "nio",
        NioEventLoopGroup::new,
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
        return ACTIVE.groupFactory.apply(threads);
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
            if (!Boolean.TRUE.equals(Class.forName("io.netty.channel.epoll.Epoll").getMethod("isAvailable").invoke(null))) {
                return NIO;
            }
            Constructor<? extends EventLoopGroup> ctor = loadClass("io.netty.channel.epoll.EpollEventLoopGroup", EventLoopGroup.class)
                .getConstructor(int.class);
            Transport epoll = new Transport(
                "epoll",
                threads -> instantiate(ctor, threads),
                loadClass("io.netty.channel.epoll.EpollServerSocketChannel", ServerChannel.class),
                loadClass("io.netty.channel.epoll.EpollSocketChannel", SocketChannel.class),
                loadClass("io.netty.channel.epoll.EpollDatagramChannel", DatagramChannel.class)
            );
            logger.info("[transport] native {} transport enabled", epoll.name);
            return epoll;
        } catch (Throwable ignored) {
            return NIO;
        }
    }

    private static <T> Class<? extends T> loadClass(String name, Class<T> type) throws ClassNotFoundException {
        return Class.forName(name).asSubclass(type);
    }

    private static EventLoopGroup instantiate(Constructor<? extends EventLoopGroup> ctor, int threads) {
        try {
            return ctor.newInstance(threads);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to create EpollEventLoopGroup", e);
        }
    }

    private static final class Transport {
        final String name;
        final IntFunction<EventLoopGroup> groupFactory;
        final Class<? extends ServerChannel> serverChannelClass;
        final Class<? extends SocketChannel> socketChannelClass;
        final Class<? extends DatagramChannel> datagramChannelClass;

        Transport(String name,
                  IntFunction<EventLoopGroup> groupFactory,
                  Class<? extends ServerChannel> serverChannelClass,
                  Class<? extends SocketChannel> socketChannelClass,
                  Class<? extends DatagramChannel> datagramChannelClass) {
            this.name = name;
            this.groupFactory = groupFactory;
            this.serverChannelClass = serverChannelClass;
            this.socketChannelClass = socketChannelClass;
            this.datagramChannelClass = datagramChannelClass;
        }
    }
}
