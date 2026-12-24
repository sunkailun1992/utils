package com.kellen.config.dubbo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.function.IntSupplier;

/**
 * 给测试里的 Dubbo 提供方取端口（规则见 TESTING_SPEC「测试稳定性」）。
 *
 * <p>Dubbo 把 {@code 127.*} 当作任意地址、绑在通配地址上，消费方连的却是回环或本机地址，所以端口要在两种地址上都没人占：
 * <ul>
 *   <li>先在回环地址上让内核分一个：通配地址上分到的端口号在 macOS 上可能正被别的进程在 {@code 127.0.0.1} 上监听，
 *       消费方连过去就进了那个进程；端口写 {@code -1} 让 Dubbo 自己找也是在通配地址上找，同样会分到这种端口。</li>
 *   <li>再关掉地址复用、在通配地址上把这个端口显式绑一次：别的进程占着通配地址的同一端口时，回环地址上探不出来，
 *       Dubbo 一绑就报 Address already in use。绑不上就换一个再来。</li>
 * </ul>
 */
public final class DubboTestPorts {

    /** 连取这么多个都被占着就放弃：正常情况下第一个就能用。 */
    static final int ATTEMPTS = 20;

    private DubboTestPorts() {
    }

    /**
     * @return 此刻在本机所有地址上都没人占用的端口
     */
    public static int free() {
        return free(DubboTestPorts::loopbackCandidate);
    }

    static int free(IntSupplier candidates) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            int port = candidates.getAsInt();
            if (freeOnEveryAddress(port)) {
                return port;
            }
        }
        throw new IllegalStateException("连取 " + ATTEMPTS + " 个端口都已被占用");
    }

    static int loopbackCandidate() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 不带地址复用的通配地址绑定：这个端口在任何地址上有人占着都会失败。返回前已经放开。 */
    private static boolean freeOnEveryAddress(int port) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(port), 1);
            return true;
        } catch (BindException taken) {
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
