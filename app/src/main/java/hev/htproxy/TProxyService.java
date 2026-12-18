package hev.htproxy;

/**
 * Java-шим над libhev-socks5-tunnel.so.
 *
 * AAR hev в зависимости не добавляем: .so приходит через tools/natives.json
 * в jniLibs, поэтому здесь повторяем ровно тот JNI-контракт, который ищет
 * нативная библиотека (класс hev.htproxy.TProxyService и имена методов).
 * Сигнатуры менять нельзя: JNI ищет их по имени, а не по интерфейсу.
 */
public final class TProxyService {
    static {
        System.loadLibrary("hev-socks5-tunnel");
    }

    private TProxyService() {
    }

    public static native boolean TProxyStartService(String configPath, int fd);

    public static native boolean TProxyStopService();

    public static native boolean TProxyIsRunning();

    public static native long[] TProxyGetStats();
}
