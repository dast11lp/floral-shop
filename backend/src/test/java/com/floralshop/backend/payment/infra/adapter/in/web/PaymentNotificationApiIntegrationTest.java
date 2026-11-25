package com.floralshop.backend.payment.infra.adapter.in.web;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.floralshop.backend.TestcontainersConfiguration;
import com.floralshop.backend.payment.infra.config.RecordingPaymentIncidents;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;

// La recepción del aviso de punta a punta (ADR 0016, D.4; F, "El paso 4", decisión 6, nivel 2; tanda 2): HTTP,
// PostgreSQL real y Mercado Pago simulado con WireMock, con su adaptador y su verificador de verdad.
// - Las firmas salen de un ayudante en Java: este nivel prueba el recorrido; la fórmula la vigilan las firmas fijas
//   de MercadoPagoNotificationVerifierTest (nivel 1).
// - La referencia tiene letras y se guarda en mayúsculas, como la devuelve Mercado Pago: el aviso firma el id en
//   minúsculas y el pago se encuentra igual (decisión 2).
// - Los errores operativos los anota RecordingPaymentIncidents en lugar del log.
@SpringBootTest
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, PaymentNotificationApiIntegrationTest.Fakes.class})
class PaymentNotificationApiIntegrationTest {

    // Inventados: ni la clave ni las referencias son de Mercado Pago (ADR 0002).
    private static final String SECRET = "clave-de-avisos-inventada-para-la-ruta";
    private static final String REFERENCE = "ORDTST05ABC";
    private static final String REQUEST_ID = "4d3c2b1a-0000-4000-8000-000000000005";
    private static final String TS = "1795473342";
    private static final String PATH = "/api/v1/payment-notifications/mercadopago";

    @RegisterExtension
    static WireMockExtension mercadoPago = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void mercadoPagoProperties(DynamicPropertyRegistry registry) {
        registry.add("payment.mercadopago.base-url", mercadoPago::baseUrl);
        registry.add("payment.mercadopago.access-token", () -> "APP_USR-credencial-inventada");
        registry.add("payment.mercadopago.webhook-secret", () -> SECRET);
    }

    @TestConfiguration
    static class Fakes {

        @Bean
        @Primary
        RecordingPaymentIncidents recordingPaymentIncidents() {
            return new RecordingPaymentIncidents();
        }
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    RecordingPaymentIncidents incidents;

    private long slotId;
    private final List<Long> orders = new ArrayList<>();

    @BeforeEach
    void setUp() {
        incidents.clear();
        slotId = jdbc.queryForObject("insert into delivery_slot (slot_date, start_time, end_time, capacity, booked) "
                + "values (?, '14:00', '16:00', 4, 3) returning id", Long.class, LocalDate.of(2026, 12, 18));
    }

    @AfterEach
    void clean() {
        mercadoPago.resetAll();
        for (long order : orders) {
            jdbc.update("delete from payment where order_id = ?", order);
            jdbc.update("delete from order_line where order_id = ?", order);
            jdbc.update("delete from customer_order where id = ?", order);
        }
        jdbc.update("delete from delivery_slot where id = ?", slotId);
    }

    // ---- Unos datos ----

    private long insertPendingOrder() {
        long id = jdbc.queryForObject("insert into customer_order (public_code, status, customer_name, "
                        + "customer_email, customer_phone, delivery_address, zone_id, zone_name, shipping_fee, slot_id, "
                        + "slot_date, slot_start, slot_end, crafting_hours, slot_units, subtotal, total, "
                        + "hold_expires_at, hold_limit_at) values (?, 'PENDING_PAYMENT', 'Ana', 'ana@example.com', "
                        + "'3000000000', 'Calle 1', 1, 'Centro', 8000, ?, '2026-12-18', '14:00', '16:00', 4, 1, "
                        + "60000, 68000, '2026-12-10T15:15:00Z', '2026-12-10T15:51:00Z') returning id", Long.class,
                UUID.randomUUID(), slotId);
        jdbc.update("insert into order_line (order_id, variant_id, product_name, variant_name, unit_price, quantity, "
                + "crafting_hours, slot_units, line_total) values (?, 1, 'Ramo', 'Mediano', 60000, 1, 4, 1, 60000)", id);
        orders.add(id);
        return id;
    }

    private long insertPendingPayment(long orderId) {
        return jdbc.queryForObject("insert into payment (order_id, provider, method, status, amount, "
                + "provider_reference) values (?, 'mercadopago', 'CARD', 'PENDING', 68000, ?) returning id",
                Long.class, orderId, REFERENCE);
    }

    private String paymentStatus(long id) {
        return jdbc.queryForObject("select status from payment where id = ?", String.class, id);
    }

    private String orderStatus(long id) {
        return jdbc.queryForObject("select status from customer_order where id = ?", String.class, id);
    }

    private UUID orderCode(long id) {
        return jdbc.queryForObject("select public_code from customer_order where id = ?", UUID.class, id);
    }

    // La forma de una order aprobada en el sandbox (ADR 0016, H, #17), con ids inventados.
    private static void mercadoPagoApproves() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(okJson("""
                {"id": "%s", "status": "processed", "status_detail": "accredited",
                 "created_date": "2026-12-10T15:00:00.000Z", "expiration_time": "PT15M", "total_amount": "68000",
                 "transactions": {"payments": [{"id": "PAYTST05", "status": "processed",
                   "status_detail": "accredited", "amount": "68000", "paid_amount": "68000"}]}}
                """.formatted(REFERENCE))));
    }

    // ---- La firma, como la arma Mercado Pago (V8): las partes que vienen, el id en minúsculas ----

    private static String signature(String secret, String id, String requestId) {
        StringBuilder manifest = new StringBuilder();
        if (id != null) {
            manifest.append("id:").append(id.toLowerCase(Locale.ROOT)).append(';');
        }
        if (requestId != null) {
            manifest.append("request-id:").append(requestId).append(';');
        }
        manifest.append("ts:").append(TS).append(';');
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(manifest.toString().getBytes(StandardCharsets.UTF_8));
            return "ts=" + TS + ",v1=" + HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    // Un aviso a la dirección dada (ruta y parámetros tal cual), firmado para ese id.
    private static MockHttpServletRequestBuilder notice(String pathAndQuery, String signedId) {
        return post(URI.create(pathAndQuery))
                .header("x-signature", signature(SECRET, signedId, REQUEST_ID))
                .header("x-request-id", REQUEST_ID);
    }

    private ResultActions send(MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request);
    }

    // ---- Lo normal ----

    // El aviso de un cobro aprobado: el pago queda PAID y el pedido CONFIRMED. El id llega en mayúsculas, se firma en
    // minúsculas y al coordinador le llega tal cual: así se encuentra el pago.
    @Test
    void aValidNoticeConfirmsTheOrder() throws Exception {
        long order = insertPendingOrder();
        long payment = insertPendingPayment(order);
        mercadoPagoApproves();

        // Como llega de verdad: con un cuerpo JSON que no se lee (su id es otro a propósito).
        send(notice(PATH + "?data.id=" + REFERENCE + "&type=order", REFERENCE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\": \"order.processed\", \"type\": \"order\", \"data\": {\"id\": \"ORDTST99ZZZ\"}}"))
                .andExpect(status().isOk())
                .andExpect(content().string(""));

        assertThat(paymentStatus(payment)).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        mercadoPago.verify(1, getRequestedFor(urlEqualTo("/v1/orders/" + REFERENCE)));
        assertThat(incidents.calls).containsExactly("paymentStatusChanged " + orderCode(order) + " " + payment + " "
                + REFERENCE + " PENDING PAID CONFIRMED null");
    }

    // El mismo aviso otra vez: se consulta de nuevo (D.2) y responde 200 sin cambiar nada ni escribir otra línea.
    @Test
    void aRepeatedNoticeChangesNothing() throws Exception {
        long order = insertPendingOrder();
        long payment = insertPendingPayment(order);
        mercadoPagoApproves();
        send(notice(PATH + "?data.id=" + REFERENCE + "&type=order", REFERENCE)).andExpect(status().isOk());
        incidents.clear();

        send(notice(PATH + "?data.id=" + REFERENCE + "&type=order", REFERENCE))
                .andExpect(status().isOk())
                .andExpect(content().string(""));

        assertThat(paymentStatus(payment)).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        mercadoPago.verify(2, getRequestedFor(urlEqualTo("/v1/orders/" + REFERENCE)));
        assertThat(incidents.calls).isEmpty();
    }

    // ---- La firma (D.4, paso 1) ----

    // Firmado con otra clave: 401 sin cuerpo, no se consulta a Mercado Pago ni cambia nada, y queda el motivo.
    @Test
    void aWrongSignatureIsRejectedWithoutQuerying() throws Exception {
        long order = insertPendingOrder();
        long payment = insertPendingPayment(order);
        mercadoPagoApproves();

        send(post(URI.create(PATH + "?data.id=" + REFERENCE + "&type=order"))
                .header("x-signature", signature("otra-clave-inventada", REFERENCE, REQUEST_ID))
                .header("x-request-id", REQUEST_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string(""));

        assertThat(paymentStatus(payment)).isEqualTo("PENDING");
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).containsExactly(
                "notificationRejected mercadopago SIGNATURE_MISMATCH " + REFERENCE + " " + TS + " true");
    }

    // Sin firma: 401 y su motivo.
    @Test
    void aNoticeWithoutSignatureIsRejected() throws Exception {
        send(post(URI.create(PATH + "?data.id=" + REFERENCE)).header("x-request-id", REQUEST_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string(""));

        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).containsExactly(
                "notificationRejected mercadopago MISSING_SIGNATURE " + REFERENCE + " null true");
    }

    // Un "data.id" en el cuerpo de un formulario no va firmado y no cuenta: solo vale el de la dirección. Aquí la
    // firma sería válida si se leyera el del cuerpo; como no se lee, el id no está y la firma no coincide.
    @Test
    void anIdInAFormBodyDoesNotCount() throws Exception {
        long order = insertPendingOrder();
        long payment = insertPendingPayment(order);
        mercadoPagoApproves();

        send(notice(PATH + "?type=order", REFERENCE)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .content("data.id=" + REFERENCE))
                .andExpect(status().isUnauthorized());

        assertThat(paymentStatus(payment)).isEqualTo("PENDING");
        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).containsExactly(
                "notificationRejected mercadopago SIGNATURE_MISMATCH null " + TS + " true");
    }

    // Los repetidos llegan al verificador con sus repeticiones (decisión 2): un "data.id" dos veces se rechaza,
    // aunque la firma sea válida para el primero.
    @Test
    void aRepeatedIdReachesTheVerifierAndIsRejected() throws Exception {
        send(notice(PATH + "?data.id=" + REFERENCE + "&data.id=ORDTST99ZZZ&type=order", REFERENCE))
                .andExpect(status().isUnauthorized());

        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).containsExactly(
                "notificationRejected mercadopago REPEATED_REFERENCE " + REFERENCE + " " + TS + " true");
    }

    // Lo mismo con la firma: dos "x-signature", aunque la primera sea válida, son un formato inválido.
    @Test
    void aRepeatedSignatureReachesTheVerifierAndIsRejected() throws Exception {
        send(notice(PATH + "?data.id=" + REFERENCE + "&type=order", REFERENCE)
                .header("x-signature", signature("otra-clave-inventada", REFERENCE, REQUEST_ID)))
                .andExpect(status().isUnauthorized());

        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).containsExactly(
                "notificationRejected mercadopago MALFORMED_SIGNATURE " + REFERENCE + " null true");
    }

    // ---- Lo que no es de ningún pago ----

    // Una referencia que no es nuestra: 200, sin consultar a Mercado Pago (D.4, paso 2).
    @Test
    void anUnknownReferenceAnswers200WithoutQuerying() throws Exception {
        send(notice(PATH + "?data.id=ORDTST99ZZZ&type=order", "ORDTST99ZZZ"))
                .andExpect(status().isOk())
                .andExpect(content().string(""));

        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).containsExactly("unknownReference mercadopago ORDTST99ZZZ");
    }

    // El tema no se filtra (decisión 3): un aviso de otro tema, bien firmado, termina como referencia desconocida.
    @Test
    void aNoticeOfAnotherTopicEndsAsAnUnknownReference() throws Exception {
        send(notice(PATH + "?data.id=123456789&type=payment", "123456789"))
                .andExpect(status().isOk());

        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).containsExactly("unknownReference mercadopago 123456789");
    }

    // Bien firmado sin id: 200 y una línea; no hay nada que procesar (decisión 3).
    @Test
    void aSignedNoticeWithoutIdAnswers200AndIsReported() throws Exception {
        send(notice(PATH + "?type=order", null))
                .andExpect(status().isOk())
                .andExpect(content().string(""));

        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).containsExactly("notificationWithoutReference mercadopago");
    }

    // Un parámetro sin "=" no tiene valor, y un valor vacío cuenta como que no vino (decisión 2): firmado sin id, es
    // un aviso sin id. Nunca un error interno.
    @Test
    void aParameterWithoutValueCountsAsAbsent() throws Exception {
        send(notice(PATH + "?data.id&type=order", null))
                .andExpect(status().isOk())
                .andExpect(content().string(""));

        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).containsExactly("notificationWithoutReference mercadopago");
    }

    // La dirección se decodifica como la decodifica el servidor, antes de firmar y de buscar el pago. Cada fila: lo
    // que llega después del "?" y el id que debe salir. El aviso va firmado para ese id; si se decodificara mal, la
    // firma no coincidiría (401) o el id llegaría distinto al coordinador. La dirección se pone a mano, tal cual.
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            // El disfraz más simple: "%5A" es la "Z".
            "data.id=ORDTST99%5AZZ&type=order    | ORDTST99ZZZ",
            // Las letras del disfraz también en minúscula.
            "data.id=ORDTST99%5aZZ&type=order    | ORDTST99ZZZ",
            // Un "&" disfrazado es parte del id: se separa antes de decodificar (si no, serían dos ids).
            "data.id=ORD%26X&type=order          | ORD&X",
            // Un "=" sin disfrazar dentro del valor: el nombre termina en el primer "=", no en el último.
            "data.id=ORD=X&type=order            | ORD=X",
            // El "+" es un espacio, como lo lee el servidor...
            "data.id=ORD+X&type=order            | ORD X",
            // ...y el "+" disfrazado es un "+" de verdad.
            "data.id=ORD%2BX&type=order          | ORD+X",
            // Una letra con tilde, en UTF-8 (dos bytes).
            "data.id=ORD%C3%91&type=order        | ORDÑ",
            // El nombre también se decodifica: "data%2Eid" es "data.id".
            "data%2Eid=ORDX&type=order           | ORDX",
    })
    void theQueryIsDecodedLikeTheServerDoes(String query, String id) throws Exception {
        send(notice(PATH, id).with(request -> {
            request.setQueryString(query);
            return request;
        }))
                .andExpect(status().isOk())
                .andExpect(content().string(""));

        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).containsExactly("unknownReference mercadopago " + id);
    }

    // ---- Reintentar ----

    // Mercado Pago no responde bien a la consulta: 503 sin cuerpo para que reintente, y no cambia nada.
    @Test
    void aFailingQueryAnswers503() throws Exception {
        long order = insertPendingOrder();
        long payment = insertPendingPayment(order);
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(aResponse().withStatus(500)));

        send(notice(PATH + "?data.id=" + REFERENCE + "&type=order", REFERENCE))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(""));

        assertThat(paymentStatus(payment)).isEqualTo("PENDING");
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(incidents.calls).singleElement().asString().startsWith("gatewayQueryFailed " + payment + " ");
    }

    // ---- Lo que no es un aviso ----

    // Una pasarela sin verificador: 404 sin cuerpo y sin línea.
    @Test
    void anUnknownProviderAnswers404() throws Exception {
        send(notice("/api/v1/payment-notifications/otrapasarela?data.id=" + REFERENCE, REFERENCE))
                .andExpect(status().isNotFound())
                .andExpect(content().string(""));

        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).isEmpty();
    }

    // Una dirección mal codificada: 400 sin cuerpo y sin línea; Mercado Pago nunca la manda (decisión del
    // 2026-11-24, opción A). MockMvc no deja armar esa dirección, así que se pone a mano.
    @ParameterizedTest
    @ValueSource(strings = {"data.id=%zz", "data.id=ORD%", "data%G1id=ORD", "type=order&data.id=OR%2"})
    void aBadlyEncodedQueryAnswers400(String query) throws Exception {
        send(notice(PATH, REFERENCE).with(request -> {
            request.setQueryString(query);
            return request;
        }))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(""));

        mercadoPago.verify(0, anyRequestedFor(anyUrl()));
        assertThat(incidents.calls).isEmpty();
    }
}
