package wsl.hook;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * 真实帧率计数钩子：由补丁过的 org.lwjgl.glfw.GLFW.glfwSwapBuffers(long) 在每帧调用。
 *
 * 只能依赖最基础的 java.io（运行在游戏侧内置 JRE 的 HotSpot 里）。
 * 每帧把「累计帧数 + nanoTime」16 字节大端写到 -Dwsl.fps.file 指定的文件里，
 * ART 侧的 GameActivity 每秒读一次算真实帧率。
 *
 * 注意：必须用 RandomAccessFile 的 seek + writeLong；之前用 FileChannel 的
 * 「带位置写」(write(Buffer, 0L)) 在这个内置 JRE 上只成功写了第一帧，之后不再更新。
 */
public final class FpsHook {
    private static final int BUF_SIZE = 16;

    private static volatile boolean ready = false;
    private static RandomAccessFile raf;
    private static long frames = 0L;

    private FpsHook() {}

    private static synchronized void init() {
        if (ready) return;
        ready = true;
        try {
            String path = System.getProperty("wsl.fps.file", "wsl_stats.bin");
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            RandomAccessFile r = new RandomAccessFile(f, "rw");
            if (r.length() < BUF_SIZE) r.setLength(BUF_SIZE);
            raf = r;
        } catch (Throwable ignored) {
            raf = null;
        }
    }

    /** 每渲染完成一帧（glfwSwapBuffers）调用一次。 */
    public static void onFrame() {
        if (!ready) init();
        frames++;
        RandomAccessFile r = raf;
        if (r == null) return;
        try {
            long now = System.nanoTime();
            synchronized (FpsHook.class) {
                r.seek(0L);
                r.writeLong(frames);
                r.writeLong(now);
            }
        } catch (Throwable ignored) {
            // 写统计文件失败不影响游戏渲染
        }
    }
}
