package org.hswebframework.web.utils;

import lombok.SneakyThrows;
import org.junit.Test;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.Assert.*;

public class DigestUtilsTest {

    @Test
    public void sha256HexUsesSha256ForIncrementalInput() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                     DigestUtils.sha256Hex(digest -> { }));
        String expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        assertEquals(expected, DigestUtils.sha256Hex(digest -> {
            digest.update((byte) 'a');
            digest.update("bc".getBytes(StandardCharsets.US_ASCII));
        }));
        assertEquals(expected, DigestUtils.sha256Hex("abc"));
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d",
                     DigestUtils.sha1Hex(digest -> digest.update("abc".getBytes(StandardCharsets.US_ASCII))));
    }

    @Test
    @SneakyThrows
    public void test() {
        Set<String> check = ConcurrentHashMap.newKeySet();

        for (int i = 0; i < 1000; i++) {
            Schedulers.parallel()
                .schedule(()->check.add(DigestUtils.md5Hex("test")));
            Schedulers.boundedElastic()
                      .schedule(()->check.add(DigestUtils.md5Hex("test")));

        }
        Thread.sleep(1000);
        System.out.println(check);
        assertEquals(1, check.size());
    }
}
