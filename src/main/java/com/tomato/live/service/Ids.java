package com.tomato.live.service;

import java.security.SecureRandom;

public final class Ids {

    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private Ids() {
    }

    public static String order() {
        return "ord_" + token(10);
    }

    public static String offer() {
        return "off_" + token(10);
    }

    public static String actor(String prefix) {
        return prefix + "_" + token(8);
    }

    public static String token(int length) {
        char[] out = new char[length];
        for (int i = 0; i < length; i++) {
            out[i] = HEX[RANDOM.nextInt(HEX.length)];
        }
        return new String(out);
    }
}
