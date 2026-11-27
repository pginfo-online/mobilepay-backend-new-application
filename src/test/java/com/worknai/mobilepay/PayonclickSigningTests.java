package com.worknai.mobilepay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient;
import org.junit.jupiter.api.Test;

class PayonclickSigningTests {
    @Test
    void signsBothExamplesWithATestOnlySecret() {
        String secret = "payonclick-test-secret";
        assertEquals("8ae8fdd6cbbea0b1bc3cf275272218ec91250130f98698c13966d49ba2ad17fb",
                PayonclickClient.sign(secret, "POST", "/ext/v1/dmt/charges", "", "1785312000",
                        "6f1d2c3b4a5e6f708192a3b4c5d6e7f8", Crypto.utf8("{\"amount\": 1000}")));
        assertEquals("4fd700e73345a77f9675c1ba09c15808bb6afdda4e65dd64d4dd74bdcd34bd84",
                PayonclickClient.sign(secret, "GET", "/ext/v1/bbps/billers", "category=electricity&page=1",
                        "1785312000", "0a1b2c3d4e5f60718293a4b5c6d7e8f9", new byte[0]));
    }
}
