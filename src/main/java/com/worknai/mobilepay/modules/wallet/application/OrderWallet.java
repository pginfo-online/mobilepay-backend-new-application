package com.worknai.mobilepay.modules.wallet.application;

import com.worknai.mobilepay.modules.ledger.application.Ledger;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class OrderWallet {
    private static final String GATEWAY = "CASHFREE_CLEARING";
    private static final String SALES = "SERVICE_REVENUE";
    private static final String COST = "PROVIDER_COST";
    private static final String PROVIDER = "PAYONCLICK_PREFUND";
    private final Ledger ledger;

    public OrderWallet(Ledger ledger) {
        this.ledger = ledger;
    }

    public void reserve(UUID payment, long amount) {
        ledger.post(payment, "CAPTURE", GATEWAY, escrow(payment), amount);
    }

    public void settle(UUID payment, long price, long providerDebit) {
        ledger.post(payment, "FULFILLMENT", escrow(payment), SALES, price);
        ledger.post(payment, "PROVIDER_DEBIT", COST, PROVIDER, providerDebit);
    }

    public void recordReturnedDebit(UUID payment, long providerDebit) {
        ledger.post(payment, "PROVIDER_DEBIT", COST, PROVIDER, providerDebit);
        ledger.post(payment, "PROVIDER_REVERSAL", PROVIDER, COST, providerDebit);
    }

    public void reverse(UUID payment, long price, long providerDebit) {
        ledger.post(payment, "FULFILLMENT_REVERSAL", SALES, escrow(payment), price);
        ledger.post(payment, "PROVIDER_REVERSAL", PROVIDER, COST, providerDebit);
    }

    public void refund(UUID payment, long amount) {
        ledger.post(payment, "CUSTOMER_REFUND", escrow(payment), GATEWAY, amount);
    }

    private String escrow(UUID payment) {
        return "ORDER_ESCROW:" + payment;
    }
}
