package com.worknai.mobilepay.common;

import java.math.BigDecimal;
import java.util.Locale;

public final class Inputs {
    public static final String IDENTIFIER = "[A-Za-z0-9_-]{1,80}";
    public static final String IDEMPOTENCY_KEY = "[A-Za-z0-9._:-]{8,128}";

    private Inputs() {}

    public static String email(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }

    public static String accountNumber(String number, boolean prepaid) {
        if (prepaid) {
            number = number.replaceFirst("^(?:\\+91|0)(?=[0-9]{10}$)", "");
        }
        if (!number.matches(prepaid ? "[0-9]{10}" : "[0-9]{4,20}")) {
            throw ApiException.invalid("INVALID_RECIPIENT_NUMBER");
        }
        return number;
    }

    public static String canonicalIndianPhone(String raw) {
        if (raw == null) {
            throw ApiException.invalid("INVALID_RECIPIENT_NUMBER");
        }
        String compact = raw.replaceAll("[\\s()-]", "");
        String ten = compact.replaceFirst("^(?:\\+91|91|0)(?=[6-9][0-9]{9}$)", "");
        if (!ten.matches("[6-9][0-9]{9}")) {
            throw ApiException.invalid("INVALID_RECIPIENT_NUMBER");
        }
        return "+91" + ten;
    }

    public static String localIndianPhone(String e164) {
        return canonicalIndianPhone(e164).substring(3);
    }

    public static String maskIndianPhone(String e164) {
        String local = localIndianPhone(e164);
        return "••••••" + local.substring(6);
    }

    public static BigDecimal rupees(long minor) {
        return BigDecimal.valueOf(minor, 2);
    }
}
