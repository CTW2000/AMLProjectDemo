package com.amlproject.tron.sync;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 硬盘压力：Linux PSI（Pressure Stall Information）里 io 的 full avg10。
 *
 * <p>PSI 文件长这样（/proc/pressure/io 是整台机器的，cgroup 目录下的 io.pressure 是那一组进程的）：
 * <pre>
 * some avg10=1.23 avg60=0.80 avg300=0.40 total=123456
 * full avg10=0.50 avg60=0.20 avg300=0.10 total=65432
 * </pre>
 * some = 至少一个任务在等硬盘的时间占比；full = 所有没闲着的任务同时都在等硬盘的时间占比。
 * 回填自己的请求一直在等硬盘读，some 几乎总是高的，说明不了别人卡没卡；full 高说明谁都干不了活，硬盘成了瓶颈。
 * avg10 是最近 10 秒的滑动平均（百分比，0–100），内核每 2 秒更新一次。
 */
@FunctionalInterface
interface IoPressure {

    /** @return full avg10，0–100 */
    double fullAvg10() throws IOException;

    static IoPressure file(String path) {
        Path p = Path.of(path);
        return () -> parseFullAvg10(Files.readString(p), path);
    }

    static double parseFullAvg10(String text, String source) throws IOException {
        for (String line : text.split("\n")) {
            if (!line.startsWith("full ")) {
                continue;
            }
            for (String field : line.split(" ")) {
                if (field.startsWith("avg10=")) {
                    try {
                        double v = Double.parseDouble(field.substring("avg10=".length()));
                        if (v >= 0 && v <= 100) {
                            return v;
                        }
                    } catch (NumberFormatException e) {
                        // 落到下面统一报错
                    }
                }
            }
        }
        throw new IOException(source + " 里没有看得懂的「full avg10=」（不是 PSI 文件？）");
    }
}
