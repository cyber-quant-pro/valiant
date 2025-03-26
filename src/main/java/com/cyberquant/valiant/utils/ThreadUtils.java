package com.cyberquant.valiant.utils;

import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * 线程管理
 */
@Slf4j
public class ThreadUtils {


    public static void waitFinish(List<Future<?>> futures) {
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (InterruptedException | ExecutionException e) {
                log.error(e.getMessage(), e);
            }
        }
    }

    public static <T> List<T> waitResult(List<Future<T>> futures) {
        List<T> results = new ArrayList<>();
        for (Future<T> f : futures) {
            try {
                T t = f.get();
                results.add(t);
            } catch (InterruptedException | ExecutionException e) {
                log.error(e.getMessage(), e);
            }

        }
        return results;
    }
}
