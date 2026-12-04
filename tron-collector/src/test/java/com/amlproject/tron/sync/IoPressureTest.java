package com.amlproject.tron.sync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IoPressureTest {

    @Test
    void readsFullAvg10NotSome(@TempDir Path dir) throws Exception {
        // 回填自己的读请求一直在等硬盘，some 总是高的；要的是 full
        Path f = Files.writeString(dir.resolve("io.pressure"),
                "some avg10=63.20 avg60=40.11 avg300=12.00 total=987654321\n"
                        + "full avg10=31.75 avg60=20.02 avg300=5.10 total=123456789\n");
        assertEquals(31.75, IoPressure.file(f.toString()).fullAvg10());
    }

    @Test
    void aFileWithoutAFullLineOrWithGarbageIsAnError(@TempDir Path dir) throws Exception {
        Path cpu = Files.writeString(dir.resolve("cpu.pressure"), "some avg10=1.00 avg60=0.00 avg300=0.00 total=1\n");
        IOException e = assertThrows(IOException.class, () -> IoPressure.file(cpu.toString()).fullAvg10());
        assertTrue(e.getMessage().contains("full avg10"), e.getMessage());
        assertThrows(IOException.class, () -> IoPressure.parseFullAvg10("full avg10=abc avg60=0.00\n", "x"));
        assertThrows(IOException.class, () -> IoPressure.parseFullAvg10("full avg10=180.00 avg60=0.00\n", "x"));
        assertThrows(IOException.class, () -> IoPressure.file(dir.resolve("missing").toString()).fullAvg10());
    }
}
