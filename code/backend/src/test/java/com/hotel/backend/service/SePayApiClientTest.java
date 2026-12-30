package com.hotel.backend.service;

import com.hotel.backend.config.SePayConfig;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class SePayApiClientTest {
    @Test
    void reconciliationRequestsBothDirectionsWithADecodableHotelLocalTimestamp() throws Exception {
        List<String> queries = new CopyOnWriteArrayList<>();
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/transactions", exchange -> {
            String query = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
            queries.add(query);
            String rows = query.contains("transfer_type=out")
                    ? "{\"id\":\"qa-debit\",\"transfer_type\":\"out\",\"amount_out\":35000}" : "";
            byte[] body = ("{\"data\":[" + rows + "]}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var stream = exchange.getResponseBody()) { stream.write(body); }
        });
        stub.start();
        try {
            SePayConfig config = new SePayConfig();
            config.setApiBaseUrl("http://127.0.0.1:" + stub.getAddress().getPort());
            config.setApiAccessToken("test-only");
            config.setApiBankAccountId("qa-account");
            var transactions = new SePayApiClient().listTransactions(config, Instant.parse("2026-01-12T09:30:00Z"));
            assertEquals(2, queries.size());
            assertTrue(queries.get(0).contains("transfer_type=in"));
            assertTrue(queries.get(1).contains("transfer_type=out"));
            for (String query : queries) {
                assertTrue(query.contains("bank_account_id=qa-account"));
                assertTrue(query.contains("transaction_date_from=2026-01-12 16:30:00"), query);
            }
            assertEquals(1, transactions.size());
            assertEquals(35000L, transactions.get(0).amountOut().longValueExact());
        } finally {
            stub.stop(0);
        }
    }
}
