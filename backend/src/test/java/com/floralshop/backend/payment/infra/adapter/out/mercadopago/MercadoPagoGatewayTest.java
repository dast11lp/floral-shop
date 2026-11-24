package com.floralshop.backend.payment.infra.adapter.out.mercadopago;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.floralshop.backend.payment.application.port.out.CancelRequest;
import com.floralshop.backend.payment.application.port.out.CancelResult;
import com.floralshop.backend.payment.application.port.out.CheckoutRequest;
import com.floralshop.backend.payment.application.port.out.CheckoutSession;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;
import com.floralshop.backend.payment.domain.exception.PaymentGatewayException;
import com.floralshop.backend.payment.domain.model.PaymentMethod;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;

// El adaptador de Mercado Pago contra una API simulada con WireMock: qué envía y cómo lee la respuesta.
// La forma de la petición y de la respuesta se comprobó contra el sandbox real el 2026-11-12.
class MercadoPagoGatewayTest {

    @RegisterExtension
    static WireMockExtension mercadoPago = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    private static final Instant NOW = Instant.parse("2026-11-20T15:00:00Z");

    // Con los tiempos reales de application.yaml: crear 5 s y 15 s; consultar y cancelar 3 s y 8 s (D.4).
    private MercadoPagoGateway gateway(String accessToken) {
        return gateway(accessToken, Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(3),
                Duration.ofSeconds(8));
    }

    // Con el token va una clave inventada, y sin token ninguna: las dos o ninguna (ADR 0016, D.4).
    private MercadoPagoGateway gateway(String accessToken, Duration creationConnect, Duration creationRead,
                                       Duration statusConnect, Duration statusRead) {
        String secret = accessToken == null || accessToken.isBlank() ? null : "clave-de-prueba-inventada";
        return gateway(accessToken, secret, creationConnect, creationRead, statusConnect, statusRead);
    }

    private MercadoPagoGateway gateway(String accessToken, String webhookSecret, Duration creationConnect,
                                       Duration creationRead, Duration statusConnect, Duration statusRead) {
        return new MercadoPagoGateway(new MercadoPagoProperties(accessToken, webhookSecret, mercadoPago.baseUrl(),
                "http://localhost:3000/pago/resultado", Duration.ofMinutes(15), creationConnect, creationRead,
                statusConnect, statusRead), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private MercadoPagoGateway gatewayWithCredentials(String accessToken, String webhookSecret) {
        return gateway(accessToken, webhookSecret, Duration.ofSeconds(5), Duration.ofSeconds(15),
                Duration.ofSeconds(3), Duration.ofSeconds(8));
    }

    // Con tiempos cortos al consultar y cancelar, para no esperar los 8 segundos reales.
    private MercadoPagoGateway gatewayWithShortStatusTimeouts() {
        return gateway("APP_USR-123", Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofMillis(500),
                Duration.ofMillis(500));
    }

    private static CheckoutRequest card(String amount) {
        return new CheckoutRequest("7f2c-pedido", "Pedido 7f2c-pedido", new BigDecimal(amount), PaymentMethod.CARD,
                "7f2c-pedido-7");
    }

    @Test
    void isConfiguredOnlyWithANonBlankAccessToken() {
        assertThat(gateway("APP_USR-123").isConfigured()).isTrue();
        assertThat(gateway("").isConfigured()).isFalse();
        assertThat(gateway("   ").isConfigured()).isFalse();
        assertThat(gateway(null).isConfigured()).isFalse();
    }

    // El token y la clave de los avisos: las dos o ninguna (decisión 7 del paso 4, 2026-11-24). Con solo una no se
    // crea el adaptador y la aplicación no arranca. El mensaje nombra la variable que falta y nunca muestra un valor.
    @Test
    void theTokenWithoutTheSecretDoesNotStart() {
        assertThatThrownBy(() -> gatewayWithCredentials("APP_USR-token-inventado-123", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MERCADOPAGO_WEBHOOK_SECRET")
                .message().doesNotContain("APP_USR-token-inventado-123");
        assertThatThrownBy(() -> gatewayWithCredentials("APP_USR-token-inventado-123", "   "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MERCADOPAGO_WEBHOOK_SECRET");
    }

    @Test
    void theSecretWithoutTheTokenDoesNotStart() {
        assertThatThrownBy(() -> gatewayWithCredentials(null, "clave-inventada-456"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MERCADOPAGO_ACCESS_TOKEN")
                .message().doesNotContain("clave-inventada-456");
        assertThatThrownBy(() -> gatewayWithCredentials(" ", "clave-inventada-456"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MERCADOPAGO_ACCESS_TOKEN");
    }

    @Test
    void bothOrNoneStart() {
        assertThat(gatewayWithCredentials("APP_USR-123", "clave-inventada").isConfigured()).isTrue();
        assertThat(gatewayWithCredentials(null, null).isConfigured()).isFalse();
        assertThat(gatewayWithCredentials("", " ").isConfigured()).isFalse();
    }

    @Test
    void createsACheckoutProOrderForCardOnly() {
        mercadoPago.stubFor(post("/v1/orders").willReturn(okJson("""
                {"id": "ORDTST01ABC", "status": "created",
                 "checkout_url": "https://www.mercadopago.com.co/checkout/v1/redirect?order_id=ORDTST01ABC"}
                """).withStatus(201)));

        CheckoutSession session = gateway("APP_USR-123").createCheckout(card("145000.00"));

        assertThat(session.providerReference()).isEqualTo("ORDTST01ABC");
        assertThat(session.checkoutUrl()).endsWith("order_id=ORDTST01ABC");
        // Vence 15 minutos después de NUESTRA hora al pedirlo (decidido el 2026-11-20).
        assertThat(session.expiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
        mercadoPago.verify(postRequestedFor(urlEqualTo("/v1/orders"))
                .withHeader("Authorization", equalTo("Bearer APP_USR-123"))
                // La llave la decide el caso de uso (pedido + intento); el adaptador la envía tal cual.
                .withHeader("X-Idempotency-Key", equalTo("7f2c-pedido-7"))
                .withRequestBody(equalToJson("""
                        {"type": "online", "processing_mode": "manual",
                         "external_reference": "7f2c-pedido",
                         "total_amount": "145000", "expiration_time": "PT15M",
                         "items": [{"title": "Pedido 7f2c-pedido", "unit_price": "145000", "quantity": 1}],
                         "config": {
                           "payment_method": {"not_allowed_types": ["bank_transfer", "ticket", "account_money"]},
                           "online": {"success_url": "http://localhost:3000/pago/resultado",
                                      "failure_url": "http://localhost:3000/pago/resultado",
                                      "pending_url": "http://localhost:3000/pago/resultado"}}}
                        """)));
    }

    // El cuerpo de error de Mercado Pago, con la forma del ejemplo de la referencia: {"errors": [{"code": ...}]}.
    private static String errors(String... codes) {
        return Stream.of(codes).map(code -> "{\"code\":\"" + code + "\",\"message\":\"...\"}")
                .collect(Collectors.joining(",", "{\"errors\":[", "]}"));
    }

    // Clasificación conservadora de los 4xx al crear una order de Checkout Pro (ADR 0016, P5, precisión del
    // 2026-11-20): "rechazada" solo si Mercado Pago dice claramente que la petición está mal o no está autorizada.
    static Stream<Arguments> clientErrors() {
        return Stream.of(
                // Rechazada: sabemos que la order no se creó.
                Arguments.of("400 con un código de petición mal hecha", 400, errors("property_value"), true),
                Arguments.of("400 con varios códigos, todos conocidos", 400,
                        errors("json_syntax_error", "required_properties"), true),
                Arguments.of("401 credenciales de prueba", 401, errors("invalid_credentials"), true),
                Arguments.of("401 token incorrecto (el código es literalmente 401)", 401, errors("401"), true),
                Arguments.of("403 sin permisos", 403, errors("forbidden"), true),
                Arguments.of("422 no se puede procesar", 422, errors("unprocessable_entity"), true),
                // Sin confirmar: no podemos afirmar que no se creó.
                Arguments.of("400 falla de idempotencia", 400, errors("idempotency_validation_failed"), false),
                Arguments.of("400 con un código conocido y uno de idempotencia", 400,
                        errors("property_value", "idempotency_validation_failed"), false),
                Arguments.of("400 con un código que la referencia no tiene", 400, errors("some_new_code"), false),
                Arguments.of("400 con la lista de errores vacía", 400, "{\"errors\":[]}", false),
                Arguments.of("400 con un cuerpo que no es JSON", 400, "<html>Bad request</html>", false),
                Arguments.of("400 sin cuerpo", 400, "", false),
                Arguments.of("400 sin el campo errors", 400, "{}", false),
                Arguments.of("400 con un error sin code", 400, "{\"errors\":[{\"message\":\"...\"}]}", false),
                // La misma regla para 401, 403 y 422: sin códigos conocidos no es "rechazada".
                Arguments.of("401 con un código que la referencia no tiene", 401, errors("some_new_code"), false),
                Arguments.of("401 sin cuerpo", 401, "", false),
                Arguments.of("401 con un cuerpo que no es JSON", 401, "<html>Unauthorized</html>", false),
                Arguments.of("403 con un código que la referencia no tiene", 403, errors("some_new_code"), false),
                Arguments.of("403 sin cuerpo", 403, "", false),
                Arguments.of("422 con un código que la referencia no tiene", 422, errors("some_new_code"), false),
                Arguments.of("422 sin cuerpo", 422, "", false),
                // Un código de otro HTTP no sirve: cada HTTP tiene su propia lista.
                Arguments.of("422 con un código que solo vale para el 400", 422, errors("property_value"), false),
                Arguments.of("409 llave ya usada", 409, errors("idempotency_key_already_used"), false),
                Arguments.of("423 llave bloqueada", 423, errors("resource_locked"), false),
                Arguments.of("429 demasiadas peticiones", 429, errors("too_many_requests"), false),
                Arguments.of("404 que la referencia no menciona", 404, "", false),
                Arguments.of("408 tiempo agotado del lado de Mercado Pago", 408, "", false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("clientErrors")
    void aClientErrorIsRejectedOnlyWhenMercadoPagoClearlySaysTheRequestIsWrong(
            String scenario, int status, String body, boolean rejected) {
        mercadoPago.stubFor(post("/v1/orders").willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));

        assertThatThrownBy(() -> gateway("APP_USR-123").createCheckout(card("145000")))
                .isInstanceOfSatisfying(PaymentGatewayException.class,
                        ex -> assertThat(ex.rejected()).isEqualTo(rejected));
    }

    // 5xx: algo falló allá; no sabemos si lo creó. No es un rechazo (D.3).
    @Test
    void aServerErrorIsAnUnconfirmedGatewayError() {
        mercadoPago.stubFor(post("/v1/orders").willReturn(aResponse().withStatus(503)));

        assertThatThrownBy(() -> gateway("APP_USR-123").createCheckout(card("145000")))
                .isInstanceOfSatisfying(PaymentGatewayException.class, ex -> assertThat(ex.rejected()).isFalse());
    }

    // Si no llega respuesta (aquí, la conexión se corta), tampoco sabemos: no es un rechazo.
    @Test
    void aBrokenConnectionIsAnUnconfirmedGatewayError() {
        mercadoPago.stubFor(post("/v1/orders").willReturn(aResponse()
                .withFault(com.github.tomakehurst.wiremock.http.Fault.CONNECTION_RESET_BY_PEER)));

        assertThatThrownBy(() -> gateway("APP_USR-123").createCheckout(card("145000")))
                .isInstanceOfSatisfying(PaymentGatewayException.class, ex -> assertThat(ex.rejected()).isFalse());
    }

    @Test
    void anAnswerWithoutCheckoutUrlIsAnUnconfirmedGatewayError() {
        mercadoPago.stubFor(post("/v1/orders").willReturn(okJson("{\"id\": \"ORDTST01ABC\"}")));

        assertThatThrownBy(() -> gateway("APP_USR-123").createCheckout(card("145000")))
                .isInstanceOfSatisfying(PaymentGatewayException.class, ex -> assertThat(ex.rejected()).isFalse());
    }

    // Ningún error al crear el cobro lleva el cuerpo de la respuesta, ni en el mensaje ni en sus causas
    // (revisión del 2026-11-22: antes, un 5xx dejaba el cuerpo completo en el log).
    static Stream<Arguments> creationAnswersWithAPrivateBody() {
        String body = "{\"errors\":[{\"code\":\"x\",\"message\":\"CUERPO_PRIVADO\\nlinea2\"}]}";
        return Stream.of(
                Arguments.of("500", 500, body),
                Arguments.of("503", 503, body),
                Arguments.of("400 rechazado", 400, "{\"errors\":[{\"code\":\"property_value\",\"message\":\"CUERPO_PRIVADO\"}]}"),
                Arguments.of("409", 409, body),
                Arguments.of("201 que no es JSON", 201, "<html>CUERPO_PRIVADO</html>"),
                Arguments.of("201 con un token que no es JSON", 201, "CUERPO_PRIVADO"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("creationAnswersWithAPrivateBody")
    void aCreationErrorNeverShowsTheBody(String scenario, int status, String body) {
        mercadoPago.stubFor(post("/v1/orders").willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));

        assertThatThrownBy(() -> gateway("APP_USR-123").createCheckout(card("145000")))
                .isInstanceOfSatisfying(PaymentGatewayException.class, ex -> {
                    for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
                        assertThat(String.valueOf(cause.getMessage())).doesNotContain("CUERPO_PRIVADO");
                    }
                });
    }

    @Test
    void aCreationErrorShowsTheHttpStatusAndTheEscapedCodes() {
        mercadoPago.stubFor(post("/v1/orders").willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"errors\":[{\"code\":\"bad\\ncode\"}]}")));

        assertThatThrownBy(() -> gateway("APP_USR-123").createCheckout(card("145000")))
                .isInstanceOf(PaymentGatewayException.class)
                .hasMessageContaining("HTTP 400")
                .hasMessageContaining("bad\\ncode")
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("\n"));
    }

    // En pesos, Mercado Pago solo acepta montos enteros. Unos centavos son un error, no se redondean.
    @Test
    void amountsAreSentInWholePesos() {
        assertThat(MercadoPagoGateway.pesos(new BigDecimal("145000.00"))).isEqualTo("145000");
        assertThatThrownBy(() -> MercadoPagoGateway.pesos(new BigDecimal("145000.50")))
                .isInstanceOf(ArithmeticException.class);
    }

    // ---- La consulta del estado (ADR 0016, D.4 y F, "El adaptador de la pasarela", puntos 1 y 2) ----

    private static final String REFERENCE = "ORDTST01ABC";

    // Un texto que no debe aparecer nunca en un error: representa lo que traiga el cuerpo de la respuesta.
    private static final String PRIVATE = "CUERPO_PRIVADO";

    // La forma de una order aprobada en el sandbox (H, #17), con ids inventados.
    private static String approvedOrder(String id) {
        return """
                {"id": "%s", "status": "processed", "status_detail": "accredited",
                 "created_date": "2026-11-20T14:50:00.000Z", "expiration_time": "PT15M", "total_amount": "145000",
                 "transactions": {"payments": [{"id": "PAYTST01", "status": "processed",
                   "status_detail": "accredited", "amount": "145000", "paid_amount": "145000"}]}}
                """.formatted(id);
    }

    @Test
    void queriesTheOrderAndTranslatesIt() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(okJson(approvedOrder(REFERENCE))));

        GatewayStatus status = gateway("APP_USR-123").queryStatus(REFERENCE);

        assertThat(status.outcome()).isEqualTo(Outcome.APPROVED);
        assertThat(status.providerStatus()).isEqualTo("processed");
        assertThat(status.providerStatusDetail()).isEqualTo("accredited");
        assertThat(status.approvedTransactionsAnomaly()).isFalse();
        mercadoPago.verify(getRequestedFor(urlEqualTo("/v1/orders/" + REFERENCE))
                .withHeader("Authorization", equalTo("Bearer APP_USR-123")));
    }

    // Un 200 válido con un valor que no conocemos no es una respuesta anómala: es un resultado no reconocido.
    @Test
    void aValidAnswerWithAnUnknownPairIsUnrecognizedAndNotAnError() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(okJson("""
                {"id": "ORDTST01ABC", "status": "action_required", "status_detail": "waiting_capture"}
                """)));

        GatewayStatus status = gateway("APP_USR-123").queryStatus(REFERENCE);

        assertThat(status.outcome()).isEqualTo(Outcome.UNRECOGNIZED);
        assertThat(status.providerStatusDetail()).isEqualTo("waiting_capture");
    }

    // Dentro de un 200 válido, un campo de otro tipo no lanza: enciende la marca de A.22.
    @Test
    void aValidAnswerWithAnUnreadableAmountRaisesTheFlagAndIsNotAnError() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(okJson(
                approvedOrder(REFERENCE).replace("\"paid_amount\": \"145000\"", "\"paid_amount\": {\"x\": 1}"))));

        GatewayStatus status = gateway("APP_USR-123").queryStatus(REFERENCE);

        assertThat(status.outcome()).isEqualTo(Outcome.APPROVED);
        assertThat(status.approvedTransactionsAnomaly()).isTrue();
    }

    // Con el lector de JSON de producción, un número con un exponente enorme se lee como BigDecimal. Tiene que
    // dar la marca y no dejar la consulta trabajando sin fin (revisión del 2026-11-22).
    @Test
    void anAmountWithAHugeExponentRaisesTheFlagQuickly() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(okJson(
                approvedOrder(REFERENCE).replace("\"paid_amount\": \"145000\"", "\"paid_amount\": 1e99999999"))));

        GatewayStatus status = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> gateway("APP_USR-123").queryStatus(REFERENCE));

        assertThat(status.outcome()).isEqualTo(Outcome.APPROVED);
        assertThat(status.approvedTransactionsAnomaly()).isTrue();
    }

    private static String errorWithPrivateMessage(String code) {
        return "{\"errors\":[{\"code\":\"" + code + "\",\"message\":\"" + PRIVATE + "\"}]}";
    }

    // Todo lo que no es un 200 en JSON con el mismo id cuenta como "no respondió" (F, punto 2).
    static Stream<Arguments> anomalousAnswers() {
        return Stream.of(
                Arguments.of("401 token de otra cuenta o vencido", 401, errorWithPrivateMessage("unauthorized")),
                Arguments.of("403 sin permisos", 403, errorWithPrivateMessage("forbidden")),
                Arguments.of("404 cobro inexistente o de otra cuenta", 404, errorWithPrivateMessage("order_not_found")),
                Arguments.of("429 demasiadas peticiones", 429, errorWithPrivateMessage("too_many_requests")),
                Arguments.of("400 petición mal hecha", 400, errorWithPrivateMessage("invalid_path_param")),
                Arguments.of("500 error de Mercado Pago", 500, errorWithPrivateMessage("internal_error")),
                Arguments.of("200 que no es JSON", 200, "<html>" + PRIVATE + "</html>"),
                Arguments.of("200 sin cuerpo", 200, ""),
                Arguments.of("200 con una lista JSON", 200, "[\"" + PRIVATE + "\"]"),
                Arguments.of("200 con otro id", 200, approvedOrder("ORDTST99OTRO")),
                Arguments.of("200 sin id", 200, "{\"status\": \"processed\", \"detail\": \"" + PRIVATE + "\"}"),
                Arguments.of("200 con el id como número", 200, "{\"id\": 1, \"status\": \"processed\"}"),
                Arguments.of("201 en vez de 200", 201, approvedOrder(REFERENCE)),
                Arguments.of("204 sin contenido", 204, ""));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("anomalousAnswers")
    void anAnomalousAnswerIsTreatedAsNoAnswerWithoutShowingTheBody(String scenario, int status, String body) {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));

        assertThatThrownBy(() -> gateway("APP_USR-123").queryStatus(REFERENCE))
                .isInstanceOfSatisfying(PaymentGatewayException.class, ex -> {
                    assertThat(ex.rejected()).isFalse();
                    assertThat(ex.getMessage()).contains(REFERENCE);
                    // Ni el mensaje ni sus causas llevan el cuerpo de la respuesta.
                    for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
                        assertThat(String.valueOf(cause.getMessage())).doesNotContain(PRIVATE);
                    }
                });
    }

    @Test
    void theErrorShowsTheHttpStatusAndTheErrorCodes() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/json").withBody(errorWithPrivateMessage("order_not_found"))));

        assertThatThrownBy(() -> gateway("APP_USR-123").queryStatus(REFERENCE))
                .isInstanceOf(PaymentGatewayException.class)
                .hasMessageContaining("HTTP 404")
                .hasMessageContaining("order_not_found");
    }

    // Los códigos de error vienen de Mercado Pago: en el mensaje van escapados (F, punto 1).
    @Test
    void theErrorCodesAreEscaped() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"errors\":[{\"code\":\"bad\\ncode\"}]}")));

        assertThatThrownBy(() -> gateway("APP_USR-123").queryStatus(REFERENCE))
                .isInstanceOf(PaymentGatewayException.class)
                .hasMessageContaining("bad\\ncode")
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("\n"));
    }

    @Test
    void aBrokenConnectionWhileQueryingIsNoAnswer() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(aResponse()
                .withFault(com.github.tomakehurst.wiremock.http.Fault.CONNECTION_RESET_BY_PEER)));

        assertThatThrownBy(() -> gateway("APP_USR-123").queryStatus(REFERENCE))
                .isInstanceOfSatisfying(PaymentGatewayException.class, ex -> assertThat(ex.rejected()).isFalse());
    }

    // Con tiempos cortos, para no esperar los 8 segundos reales.
    @Test
    void aSlowAnswerWhileQueryingIsNoAnswer() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(okJson(approvedOrder(REFERENCE))
                .withFixedDelay(1500)));
        MercadoPagoGateway gateway = gatewayWithShortStatusTimeouts();

        // El mensaje dice que fue un tiempo agotado, no solo "no respondió" (revisión del 2026-11-22).
        assertThatThrownBy(() -> gateway.queryStatus(REFERENCE))
                .isInstanceOfSatisfying(PaymentGatewayException.class, ex -> assertThat(ex.rejected()).isFalse())
                .hasMessageContainingAll(REFERENCE, "Timeout");
    }

    // El límite cubre también un cuerpo que llega gota a gota, no solo la espera de los encabezados:
    // si no, una respuesta lenta podría pasar de los 22 segundos del aviso (D.4).
    @Test
    void aBodyThatArrivesSlowlyWhileQueryingIsNoAnswer() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(okJson(approvedOrder(REFERENCE))
                .withChunkedDribbleDelay(10, 3000)));
        MercadoPagoGateway gateway = gatewayWithShortStatusTimeouts();

        long start = System.nanoTime();
        assertThatThrownBy(() -> gateway.queryStatus(REFERENCE)).isInstanceOf(PaymentGatewayException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(2000));
    }

    // Crear el cobro usa sus propios tiempos de la configuración, no los de consultar (D.4). Con tiempos cortos al
    // crear y largos al consultar, una respuesta lenta al crear se corta igual. Que los valores de application.yaml
    // sean 5 s y 15 s lo comprueba PaymentTimeoutSettingsIntegrationTest.
    @Test
    void aSlowAnswerWhileCreatingIsUnconfirmed() {
        mercadoPago.stubFor(post("/v1/orders").willReturn(okJson("{\"id\": \"ORDTST01ABC\", "
                + "\"checkout_url\": \"https://www.mercadopago.com.co/checkout/v1/redirect?pref_id=x\"}")
                .withFixedDelay(1500)));
        MercadoPagoGateway gateway = gateway("APP_USR-123", Duration.ofMillis(500), Duration.ofMillis(500),
                Duration.ofSeconds(3), Duration.ofSeconds(8));

        long start = System.nanoTime();
        assertThatThrownBy(() -> gateway.createCheckout(card("145000")))
                .isInstanceOfSatisfying(PaymentGatewayException.class, ex -> assertThat(ex.rejected()).isFalse());
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1400));
    }

    // La gracia de un intento a medio crear se compara con conectar + responder (D.3). Para que esa suma sea de
    // verdad lo más que se espera, el límite tiene que cubrir también un cuerpo que llega gota a gota.
    @Test
    void aBodyThatArrivesSlowlyWhileCreatingIsCutWithinTheLimit() {
        mercadoPago.stubFor(post("/v1/orders").willReturn(okJson("{\"id\": \"ORDTST01ABC\", "
                + "\"checkout_url\": \"https://www.mercadopago.com.co/checkout/v1/redirect?pref_id=x\"}")
                .withChunkedDribbleDelay(10, 3000)));
        MercadoPagoGateway gateway = gateway("APP_USR-123", Duration.ofMillis(500), Duration.ofMillis(500),
                Duration.ofSeconds(3), Duration.ofSeconds(8));

        long start = System.nanoTime();
        assertThatThrownBy(() -> gateway.createCheckout(card("145000")))
                .isInstanceOfSatisfying(PaymentGatewayException.class, ex -> assertThat(ex.rejected()).isFalse());
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(2000));
    }

    // La referencia va codificada en la ruta: una "/" o un "?" no pueden llevar la consulta a otra ruta de la API.
    @Test
    void theReferenceIsEncodedInThePath() {
        mercadoPago.stubFor(get(urlEqualTo("/v1/orders/a%2F..%2Fb%3Fx%3D1")).willReturn(okJson(approvedOrder("a/../b?x=1"))));

        GatewayStatus status = gateway("APP_USR-123").queryStatus("a/../b?x=1");

        assertThat(status.outcome()).isEqualTo(Outcome.APPROVED);
    }

    // Una redirección no se sigue: si se siguiera, el token viajaría a otra dirección.
    @Test
    void aRedirectIsNotFollowedAndIsNoAnswer() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(aResponse().withStatus(302)
                .withHeader("Location", mercadoPago.baseUrl() + "/otra")));
        mercadoPago.stubFor(get("/otra").willReturn(okJson(approvedOrder(REFERENCE))));

        assertThatThrownBy(() -> gateway("APP_USR-123").queryStatus(REFERENCE))
                .isInstanceOf(PaymentGatewayException.class)
                .hasMessageContaining("HTTP 302");
        mercadoPago.verify(0, getRequestedFor(urlEqualTo("/otra")));
    }

    // Con UNRECOGNIZED, el log muestra lo recibido recortado y escapado; lo que se devuelve no cambia (F, punto 1).
    @Test
    void anUnrecognizedValueIsLoggedClippedAndEscapedButReturnedWhole() {
        String detail = "linea1\nlinea2" + "x".repeat(300);
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(okJson(
                "{\"id\": \"ORDTST01ABC\", \"status\": \"processing\", \"status_detail\": \"linea1\\nlinea2"
                        + "x".repeat(300) + "\"}")));
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        Logger logger = (Logger) LoggerFactory.getLogger(MercadoPagoGateway.class);
        logs.start();
        logger.addAppender(logs);
        try {
            GatewayStatus status = gateway("APP_USR-123").queryStatus(REFERENCE);

            assertThat(status.outcome()).isEqualTo(Outcome.UNRECOGNIZED);
            assertThat(status.providerStatusDetail()).isEqualTo(detail);
            assertThat(logs.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage())
                        .contains(REFERENCE, "UNRECOGNIZED", "linea1\\nlinea2", "largo real: 313 caracteres")
                        .doesNotContain("\n");
            });
        } finally {
            logger.detachAppender(logs);
        }
    }

    // Un resultado conocido sin problemas no escribe nada en el log.
    @Test
    void aKnownOutcomeWritesNothingToTheLog() {
        mercadoPago.stubFor(get("/v1/orders/" + REFERENCE).willReturn(okJson(approvedOrder(REFERENCE))));
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        Logger logger = (Logger) LoggerFactory.getLogger(MercadoPagoGateway.class);
        logs.start();
        logger.addAppender(logs);
        try {
            gateway("APP_USR-123").queryStatus(REFERENCE);

            assertThat(logs.list).isEmpty();
        } finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    void aQueryWithoutReferenceIsAProgrammingError() {
        assertThatThrownBy(() -> gateway("APP_USR-123").queryStatus(" "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- La cancelación (ADR 0016, F, "El adaptador de la pasarela", puntos 3 y 5) ----

    private static final String ORDER_CODE = "3f1c2a7e-8b4d-4e21-9a55-0c6f1d2e3b4a";
    private static final CancelRequest CANCEL = new CancelRequest(REFERENCE, ORDER_CODE, 7L);
    private static final String CANCEL_PATH = "/v1/orders/" + REFERENCE + "/cancel";

    // La forma de la respuesta del sandbox al cancelar (H, comprobaciones del 2026-11-22), con ids inventados.
    private static String orderIn(String id, String status, String detail) {
        return """
                {"id": "%s", "status": "%s", "status_detail": "%s",
                 "transactions": {"payments": [{"id": "PAYTST01", "status": "canceled",
                   "status_detail": "canceled_transaction"}]}}
                """.formatted(id, status, detail);
    }

    @Test
    void aConfirmedCancellationIsCancelled() {
        mercadoPago.stubFor(post(CANCEL_PATH).willReturn(okJson(orderIn(REFERENCE, "canceled", "canceled"))));

        CancelResult result = gateway("APP_USR-123").cancelCheckout(CANCEL);

        assertThat(result.outcome()).isEqualTo(CancelResult.Outcome.CANCELLED);
        assertThat(result.confirmed()).isTrue();
        assertThat(result.httpStatus()).isEqualTo(200);
        assertThat(result.errorCodes()).isEmpty();
        mercadoPago.verify(postRequestedFor(urlEqualTo(CANCEL_PATH))
                .withHeader("Authorization", equalTo("Bearer APP_USR-123"))
                .withHeader("X-Idempotency-Key", equalTo(result.idempotencyKey())));
    }

    static Stream<Arguments> cancelAnswers() {
        return Stream.of(
                Arguments.of("409 ya cancelada o vencida", 409, errors("order_already_canceled"),
                        CancelResult.Outcome.ALREADY_CLOSED),
                Arguments.of("409 no se puede cancelar (ya pagada)", 409, errors("cannot_cancel_order"),
                        CancelResult.Outcome.NOT_CANCELLABLE),
                // Todo lo demás no confirma nada: quien necesite saber vuelve a consultar.
                Arguments.of("409 llave usada en otra petición", 409, errors("idempotency_key_already_used"),
                        CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("409 con dos códigos distintos", 409,
                        errors("order_already_canceled", "cannot_cancel_order"), CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("409 sin cuerpo", 409, "", CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("409 con un cuerpo que no es JSON", 409, "<html>conflict</html>",
                        CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("423 otra cancelación en curso", 423, errors("resource_locked"),
                        CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("404 cobro inexistente o de otra cuenta", 404, errors("order_not_found"),
                        CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("400 id mal formado", 400, errors("invalid_path_param"), CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("401 credenciales", 401, errors("unauthorized"), CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("429 demasiadas peticiones", 429, errors("too_many_requests"),
                        CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("500 error de Mercado Pago", 500, errors("internal_error"),
                        CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("200 que no es JSON", 200, "<html>ok</html>", CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("200 sin cuerpo", 200, "", CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("200 con canceled / expired", 200, orderIn(REFERENCE, "canceled", "expired"),
                        CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("200 con la order pagada", 200, orderIn(REFERENCE, "processed", "accredited"),
                        CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("200 con otro id", 200, orderIn("ORDTST99OTRO", "canceled", "canceled"),
                        CancelResult.Outcome.UNCONFIRMED),
                Arguments.of("201 en vez de 200", 201, orderIn(REFERENCE, "canceled", "canceled"),
                        CancelResult.Outcome.UNCONFIRMED));
    }

    @ParameterizedTest(name = "{0} da {3}")
    @MethodSource("cancelAnswers")
    void eachCancelAnswerGivesItsOutcomeWithoutThrowing(String scenario, int status, String body,
                                                        CancelResult.Outcome expected) {
        mercadoPago.stubFor(post(CANCEL_PATH).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));

        CancelResult result = gateway("APP_USR-123").cancelCheckout(CANCEL);

        assertThat(result.outcome()).isEqualTo(expected);
        assertThat(result.httpStatus()).isEqualTo(status);
    }

    @Test
    void theErrorCodesComeBackEscapedForTheLog() {
        mercadoPago.stubFor(post(CANCEL_PATH).willReturn(aResponse().withStatus(423)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"errors\":[{\"code\":\"resource_locked\"},{\"code\":\"bad\\ncode\"},{}]}")));

        CancelResult result = gateway("APP_USR-123").cancelCheckout(CANCEL);

        assertThat(result.errorCodes()).containsExactly("resource_locked", "bad\\ncode", "(sin valor)");
    }

    @Test
    void aBrokenConnectionWhileCancellingIsUnconfirmedWithoutThrowing() {
        mercadoPago.stubFor(post(CANCEL_PATH).willReturn(aResponse()
                .withFault(com.github.tomakehurst.wiremock.http.Fault.CONNECTION_RESET_BY_PEER)));

        CancelResult result = gateway("APP_USR-123").cancelCheckout(CANCEL);

        assertThat(result.outcome()).isEqualTo(CancelResult.Outcome.UNCONFIRMED);
        assertThat(result.httpStatus()).isNull();
    }

    // Con tiempos cortos, para no esperar los 8 segundos reales.
    @Test
    void aSlowAnswerWhileCancellingIsUnconfirmedWithoutThrowing() {
        mercadoPago.stubFor(post(CANCEL_PATH).willReturn(okJson(orderIn(REFERENCE, "canceled", "canceled"))
                .withFixedDelay(1500)));
        MercadoPagoGateway gateway = gatewayWithShortStatusTimeouts();

        CancelResult result = gateway.cancelCheckout(CANCEL);

        assertThat(result.outcome()).isEqualTo(CancelResult.Outcome.UNCONFIRMED);
        assertThat(result.httpStatus()).isNull();
    }

    // La llave es nueva en cada llamada, con el prefijo del pedido y del pago (F, punto 3; A.13).
    @Test
    void eachCancellationUsesANewKeyWithTheOrderAndPaymentPrefix() {
        mercadoPago.stubFor(post(CANCEL_PATH).willReturn(okJson(orderIn(REFERENCE, "canceled", "canceled"))));
        MercadoPagoGateway gateway = gateway("APP_USR-123");

        String first = gateway.cancelCheckout(CANCEL).idempotencyKey();
        String second = gateway.cancelCheckout(CANCEL).idempotencyKey();

        String uuid = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
        assertThat(first).matches("cancel-" + ORDER_CODE + "-7-" + uuid).hasSizeLessThanOrEqualTo(128);
        assertThat(second).matches("cancel-" + ORDER_CODE + "-7-" + uuid);
        assertThat(first).isNotEqualTo(second);
        mercadoPago.verify(postRequestedFor(urlEqualTo(CANCEL_PATH)).withHeader("X-Idempotency-Key", equalTo(first)));
        mercadoPago.verify(postRequestedFor(urlEqualTo(CANCEL_PATH)).withHeader("X-Idempotency-Key", equalTo(second)));
    }

    // El caso más largo que acepta CancelRequest (64 caracteres y el id más grande) cabe justo en 128.
    @Test
    void theLongestKeyFitsInOneHundredTwentyEightCharacters() {
        mercadoPago.stubFor(post(CANCEL_PATH).willReturn(okJson(orderIn(REFERENCE, "canceled", "canceled"))));

        CancelResult result = gateway("APP_USR-123")
                .cancelCheckout(new CancelRequest(REFERENCE, "a".repeat(64), Long.MAX_VALUE));

        assertThat(result.idempotencyKey()).hasSize(128);
        assertThat(result.outcome()).isEqualTo(CancelResult.Outcome.CANCELLED);
    }
}
