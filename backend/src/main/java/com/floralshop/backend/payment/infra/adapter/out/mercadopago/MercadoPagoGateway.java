package com.floralshop.backend.payment.infra.adapter.out.mercadopago;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.floralshop.backend.payment.application.port.out.CancelRequest;
import com.floralshop.backend.payment.application.port.out.CancelResult;
import com.floralshop.backend.payment.application.port.out.CheckoutRequest;
import com.floralshop.backend.payment.application.port.out.CheckoutSession;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.PaymentGateway;
import com.floralshop.backend.payment.domain.exception.PaymentGatewayException;
import com.floralshop.backend.payment.domain.model.PaymentMethod;
import com.floralshop.backend.payment.infra.log.LogSafe;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

// Adaptador de Mercado Pago: Checkout Pro vía la API de Orders (ADR 0003 y 0014).
// Crea una "order" y devuelve su checkout_url, la página de Mercado Pago donde paga el cliente.
// También consulta su estado (ADR 0016, D.4) y pide cancelarla (A.13, A.21 y P13).
// Capa anticorrupción: el vocabulario de Mercado Pago (order, not_allowed_types...) no sale de esta clase.
// La credencial nunca se escribe en el log ni sale en una respuesta.
@Component
class MercadoPagoGateway implements PaymentGateway {

    static final String PROVIDER = MercadoPagoProperties.PROVIDER;

    private static final Logger log = LoggerFactory.getLogger(MercadoPagoGateway.class);

    // Los montos con decimales se leen exactos, sin pasar por double.
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    // Qué tipos de Mercado Pago se excluyen para que el cliente solo vea el medio que eligió.
    // Los tipos salen de GET /v1/payment_methods de la cuenta, y Mercado Pago aceptó las dos listas
    // en el sandbox (consultado el 2026-11-12).
    // Efecty (ticket) y el dinero en cuenta siempre quedan fuera (ADR 0012).
    private static final Map<PaymentMethod, List<String>> EXCLUDED_TYPES = Map.of(
            PaymentMethod.CARD, List.of("bank_transfer", "ticket", "account_money"),
            PaymentMethod.PSE, List.of("credit_card", "debit_card", "prepaid_card", "ticket", "account_money"));

    private final MercadoPagoProperties properties;
    private final Clock clock;
    private final MercadoPagoOrderTranslator translator;
    // Un cliente para crear el cobro y otro, con tiempos más cortos, para consultarlo y cancelarlo (ADR 0016, D.4
    // y A.21). Los tiempos vienen de la configuración. La consulta cabe en los 22 segundos del aviso; la consulta
    // más la cancelación de A.21 pueden pasarse en el peor caso, y eso está aceptado (D.4, excepción del
    // 2026-11-21).
    private final RestClient creationHttp;
    private final RestClient statusHttp;

    MercadoPagoGateway(MercadoPagoProperties properties, Clock clock) {
        requireBothCredentialsOrNone(properties);
        this.properties = properties;
        this.clock = clock;
        this.translator = new MercadoPagoOrderTranslator(clock);
        this.creationHttp = restClient(properties.baseUrl(), properties.creationConnectTimeout(),
                properties.creationReadTimeout());
        this.statusHttp = restClient(properties.baseUrl(), properties.statusConnectTimeout(),
                properties.statusReadTimeout());
    }

    // El token y la clave de los avisos van juntos: las dos o ninguna (ADR 0016, D.4, paso 1; decisión 7 del paso 4,
    // 2026-11-24). Con el token sin la clave, Mercado Pago cobraría pagos que ningún aviso podría confirmar; con la
    // clave sin el token, no se podría crear ni consultar un cobro. Con solo una, la aplicación no arranca: el problema
    // se ve al desplegar, antes de que entre un cliente. Sin ninguna, arranca sin ofrecer Mercado Pago (pruebas, CI).
    // La revisión va aquí y no en MercadoPagoProperties: el mensaje lo armamos nosotros y nombra solo la variable que
    // falta, nunca un valor (un fallo al leer la configuración lo arma Spring, que podría mostrar los valores).
    private static void requireBothCredentialsOrNone(MercadoPagoProperties properties) {
        if (properties.hasAccessToken() && !properties.hasWebhookSecret()) {
            throw new IllegalStateException("Mercado Pago tiene el token (MERCADOPAGO_ACCESS_TOKEN) pero le falta la "
                    + "clave de los avisos (MERCADOPAGO_WEBHOOK_SECRET, payment.mercadopago.webhook-secret). Se "
                    + "configuran las dos o ninguna: sin la clave, ningún pago se podría confirmar (ADR 0016, D.4).");
        }
        if (!properties.hasAccessToken() && properties.hasWebhookSecret()) {
            throw new IllegalStateException("Mercado Pago tiene la clave de los avisos (MERCADOPAGO_WEBHOOK_SECRET) "
                    + "pero le falta el token (MERCADOPAGO_ACCESS_TOKEN, payment.mercadopago.access-token). Se "
                    + "configuran las dos o ninguna (ADR 0016, D.4).");
        }
    }

    // HTTP/1.1 y tiempos máximos: si Mercado Pago no responde, se sabe en segundos, sin dejar la petición colgada.
    // (Con HTTP/2 sin TLS, el cliente de Java falla contra WireMock.)
    private static RestClient restClient(String baseUrl, Duration connectTimeout, Duration readTimeout) {
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Override
    public String provider() {
        return PROVIDER;
    }

    @Override
    public boolean isConfigured() {
        return properties.hasAccessToken();
    }

    @Override
    public CheckoutSession createCheckout(CheckoutRequest request) {
        List<String> excluded = EXCLUDED_TYPES.get(request.method());
        if (excluded == null) {
            throw new IllegalArgumentException("Mercado Pago no maneja el medio " + request.method());
        }
        String amount = pesos(request.amount());
        String returnUrl = properties.returnUrl();

        Map<String, Object> body = Map.of(
                "type", "online",
                "processing_mode", "manual", // el único valor que acepta Checkout Pro
                "external_reference", request.reference(),
                "total_amount", amount,
                "expiration_time", properties.checkoutExpiration().toString(), // ISO 8601, por ejemplo PT15M
                "items", List.of(Map.of("title", request.description(), "unit_price", amount, "quantity", 1)),
                "config", Map.of(
                        "payment_method", Map.of("not_allowed_types", excluded),
                        "online", Map.of("success_url", returnUrl, "failure_url", returnUrl,
                                "pending_url", returnUrl)));

        // El vencimiento se cuenta con NUESTRO reloj, tomado justo antes de pedir el cobro (decidido el
        // 2026-11-20). Queda unos segundos antes que el de Mercado Pago: al cliente nunca se le dice una hora
        // que ya pasó, y el job espera un margen después del vencimiento (ADR 0016, A.19).
        Instant expiresAt = clock.instant().plus(properties.checkoutExpiration());
        try {
            OrderResponse response = creationHttp.post()
                    .uri("/v1/orders")
                    .header("Authorization", "Bearer " + properties.accessToken())
                    // Una llave por intento de pago: si la misma petición se repite por un fallo de red,
                    // Mercado Pago devuelve el mismo cobro en vez de crear otro.
                    .header("X-Idempotency-Key", request.idempotencyKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(OrderResponse.class);
            if (response == null || response.id() == null || response.checkoutUrl() == null) {
                throw new PaymentGatewayException("Mercado Pago respondió sin id o sin checkout_url", null);
            }
            return new CheckoutSession(response.id(), response.checkoutUrl(), expiresAt);
        } catch (HttpClientErrorException ex) {
            // Un 4xx no basta para saber que la order no existe: ver surelyNotCreated (ADR 0016, P5).
            // Como en la consulta: el HTTP y los códigos escapados; sin el cuerpo y sin la excepción original
            // como causa, porque su mensaje lleva el cuerpo (revisión del 2026-11-22).
            List<String> codes = errorCodes(ex);
            boolean rejected = surelyNotCreated(ex.getStatusCode().value(), codes);
            throw new PaymentGatewayException((rejected ? "Mercado Pago rechazó el cobro: "
                    : "Mercado Pago no confirmó si creó el cobro: ") + "HTTP " + ex.getStatusCode().value()
                    + ", códigos " + LogSafe.texts(codes), null, rejected);
        } catch (RestClientResponseException ex) {
            // Un 5xx: no sabemos si lo creó (D.3). Tampoco aquí va el cuerpo.
            throw new PaymentGatewayException("Mercado Pago no pudo crear el cobro: HTTP " + ex.getStatusCode().value()
                    + ", códigos " + LogSafe.texts(errorCodes(ex)), null);
        } catch (RestClientException ex) {
            // No respondió, se agotó el tiempo, o la respuesta no se pudo leer: no sabemos si lo creó (D.3).
            throw noAnswer("Mercado Pago no pudo crear el cobro", ex);
        }
    }

    // "No respondió", con la causa de red si la hay (por ejemplo, "HttpTimeoutException: request timed out" o
    // "ConnectException"), para distinguir un tiempo agotado de una conexión rechazada.
    // Solo se muestra el mensaje, y solo se encadena la excepción, si la causa es de red: un IOException del propio
    // Java (java.* o javax.net.*). Un error al leer el JSON puede citar un trozo del cuerpo, y el cuerpo nunca va
    // al log (revisión del 2026-11-22). En Jackson 2 esos errores también son IOException; por eso se mira el
    // paquete y no solo el tipo.
    private static PaymentGatewayException noAnswer(String what, RestClientException ex) {
        // Con un tope de vueltas: una cadena de causas en círculo no puede dejar esto girando sin fin.
        Throwable root = ex;
        for (int depth = 0; depth < 20 && root.getCause() != null && root.getCause() != root; depth++) {
            root = root.getCause();
        }
        String type = root.getClass().getName();
        if (root instanceof IOException && (type.startsWith("java.") || type.startsWith("javax.net."))) {
            String detail = root.getClass().getSimpleName()
                    + (root.getMessage() == null ? "" : ": " + root.getMessage());
            return new PaymentGatewayException(what + ": " + LogSafe.text(detail), ex);
        }
        return new PaymentGatewayException(what + ": " + root.getClass().getSimpleName(), null);
    }

    // GET /v1/orders/{id} (ADR 0016, F, "El adaptador de la pasarela", puntos 1, 2 y 4).
    // Solo se traduce un 200 en JSON, con el mismo id que se pidió. Todo lo demás es como no haber respondido:
    // se lanza PaymentGatewayException con el HTTP, los códigos de error y la referencia; nunca el cuerpo.
    // Dentro de ese 200, nada lanza: lo resuelve el traductor (UNRECOGNIZED o la marca de A.22).
    @Override
    public GatewayStatus queryStatus(String providerReference) {
        if (providerReference == null || providerReference.isBlank()) {
            throw new IllegalArgumentException("La referencia del cobro es obligatoria");
        }
        String reference = LogSafe.text(providerReference);
        ResponseEntity<String> response;
        try {
            response = statusHttp.get()
                    .uri("/v1/orders/{id}", providerReference)
                    .header("Authorization", "Bearer " + properties.accessToken())
                    .retrieve()
                    .toEntity(String.class);
        } catch (RestClientResponseException ex) {
            // Sin la excepción original como causa: su mensaje lleva el cuerpo de la respuesta.
            throw new PaymentGatewayException("Mercado Pago respondió HTTP " + ex.getStatusCode().value()
                    + " a la consulta del cobro " + reference + ", códigos " + LogSafe.texts(errorCodes(ex)), null);
        } catch (RestClientException ex) {
            // No respondió: tiempo agotado o conexión cortada.
            throw noAnswer("Mercado Pago no respondió a la consulta del cobro " + reference, ex);
        }
        if (response.getStatusCode().value() != 200) {
            throw new PaymentGatewayException("Mercado Pago respondió HTTP " + response.getStatusCode().value()
                    + " a la consulta del cobro " + reference + " (solo se acepta 200)", null);
        }
        JsonNode order = readJson(response.getBody());
        if (order == null || !order.isObject()) {
            throw new PaymentGatewayException("Mercado Pago respondió 200 a la consulta del cobro " + reference
                    + " con un cuerpo que no es un objeto JSON", null);
        }
        JsonNode id = order.get("id");
        if (id == null || !id.isString() || !providerReference.equals(id.stringValue())) {
            throw new PaymentGatewayException("Mercado Pago respondió 200 a la consulta del cobro " + reference
                    + " con otro id o sin id", null);
        }

        MercadoPagoOrderTranslator.Translation translation = translator.translate(order);
        if (translation.problem() != null) {
            // El detalle con el vocabulario de Mercado Pago. El error operativo con el pedido y el pago lo escribe
            // quien consulta. Los valores, recortados y escapados (punto 1).
            GatewayStatus status = translation.status();
            log.warn("Consulta a Mercado Pago del cobro {}: resultado {}, {} (estado: {}, detalle: {})",
                    reference, status.outcome(), translation.problem(),
                    LogSafe.text(status.providerStatus()), LogSafe.text(status.providerStatusDetail()));
        }
        return translation.status();
    }

    // El largo máximo de X-Idempotency-Key según la referencia de Mercado Pago.
    static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    // POST /v1/orders/{id}/cancel (ADR 0016, F, "El adaptador de la pasarela", puntos 3 y 5).
    // Nunca lanza por culpa de Mercado Pago: el resultado lo dice, y solo CANCELLED confirma.
    // La llave es nueva en cada llamada: un reintento es una cancelación nueva (A.13). La línea de log de cada
    // cancelación la escribe quien la pide, que sabe por qué.
    @Override
    public CancelResult cancelCheckout(CancelRequest request) {
        String key = "cancel-" + request.orderPublicCode() + "-" + request.paymentId() + "-" + UUID.randomUUID();
        if (key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IllegalArgumentException("La llave de la cancelación pasa de "
                    + MAX_IDEMPOTENCY_KEY_LENGTH + " caracteres");
        }
        try {
            ResponseEntity<String> response = statusHttp.post()
                    .uri("/v1/orders/{id}/cancel", request.providerReference())
                    .header("Authorization", "Bearer " + properties.accessToken())
                    .header("X-Idempotency-Key", key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .toEntity(String.class);
            int http = response.getStatusCode().value();
            boolean cancelled = http == 200
                    && isCanceledOrder(readJson(response.getBody()), request.providerReference());
            return new CancelResult(cancelled ? CancelResult.Outcome.CANCELLED : CancelResult.Outcome.UNCONFIRMED,
                    key, http, List.of());
        } catch (RestClientResponseException ex) {
            int http = ex.getStatusCode().value();
            List<String> codes = errorCodes(ex);
            return new CancelResult(cancelOutcome(http, codes), key, http, LogSafe.texts(codes));
        } catch (RestClientException ex) {
            // No respondió: tiempo agotado o conexión cortada. No sabemos si se canceló.
            return new CancelResult(CancelResult.Outcome.UNCONFIRMED, key, null, List.of());
        }
    }

    // Un 200 solo confirma si el cuerpo se puede leer, es la misma order y quedó canceled / canceled.
    private static boolean isCanceledOrder(JsonNode order, String providerReference) {
        return order != null && order.isObject()
                && textIs(order.get("id"), providerReference)
                && textIs(order.get("status"), "canceled")
                && textIs(order.get("status_detail"), "canceled");
    }

    private static boolean textIs(JsonNode node, String expected) {
        return node != null && node.isString() && expected.equals(node.stringValue());
    }

    // Con la misma regla que al crear: el HTTP es 409, hay al menos un código y TODOS son el esperado.
    // Una mezcla o un código desconocido no confirma nada.
    static CancelResult.Outcome cancelOutcome(int status, List<String> codes) {
        if (status == 409 && !codes.isEmpty()) {
            if (codes.stream().allMatch("order_already_canceled"::equals)) {
                return CancelResult.Outcome.ALREADY_CLOSED; // cancelada antes o vencida (ADR 0016, H)
            }
            if (codes.stream().allMatch("cannot_cancel_order"::equals)) {
                return CancelResult.Outcome.NOT_CANCELLABLE; // por ejemplo, ya pagada
            }
        }
        return CancelResult.Outcome.UNCONFIRMED;
    }

    private static JsonNode readJson(String body) {
        if (body == null) {
            return null;
        }
        try {
            return JSON.readTree(body);
        } catch (JacksonException unreadable) {
            return null;
        }
    }

    // Por cada HTTP reconocido, los códigos de error que, según la referencia de POST /v1/orders en Checkout Pro
    // (consultada el 2026-11-20), dicen que la petición está mal hecha o no está autorizada: Mercado Pago no
    // creó la order. El 400 no incluye idempotency_validation_failed, que pide repetir la petición y no dice
    // si la order se creó.
    private static final Map<Integer, Set<String>> REJECTION_CODES = Map.of(
            400, Set.of("json_syntax_error", "required_properties", "unsupported_properties", "minimum_properties",
                    "property_type", "property_value", "order_items_total_amount_mismatch", "invalid_total_amount",
                    "empty_required_header", "invalid_idempotency_key_length"),
            401, Set.of("401", "invalid_credentials"),
            403, Set.of("forbidden", "pa_unauthorized_result_from_policies"),
            422, Set.of("unprocessable_entity"));

    // Clasificación conservadora, SOLO para crear una order de Checkout Pro (ADR 0016, P5, precisión del
    // 2026-11-20). Una sola regla: "rechazada" (true) solo si el HTTP está reconocido, hay al menos un código
    // de error y TODOS los códigos están en la lista de ese HTTP. Cualquier otra cosa es "sin confirmar"
    // (false): un código desconocido o sin valor, un cuerpo vacío o ilegible, 409 y 423 (la order pudo
    // crearse con esa llave), 429 y cualquier otro 4xx.
    static boolean surelyNotCreated(int status, List<String> codes) {
        Set<String> known = REJECTION_CODES.get(status);
        return known != null && !codes.isEmpty()
                && codes.stream().allMatch(code -> code != null && known.contains(code));
    }

    // Los códigos de la respuesta de error: {"errors": [{"code": "...", "message": "..."}]}.
    // Si el cuerpo está vacío o no se puede leer, no hay códigos, y eso nunca lleva a "rechazada".
    private static List<String> errorCodes(RestClientResponseException ex) {
        try {
            ErrorResponse body = ex.getResponseBodyAs(ErrorResponse.class);
            if (body == null || body.errors() == null) {
                return List.of();
            }
            return body.errors().stream().map(error -> error == null ? null : error.code()).toList();
        } catch (RuntimeException unreadable) {
            return List.of();
        }
    }

    // En pesos colombianos, Mercado Pago solo acepta montos enteros ("145000", no "145000.00").
    // Comprobado en el sandbox el 2026-11-12. Si el monto tuviera centavos, es un error: se avisa en vez de redondear.
    static String pesos(BigDecimal amount) {
        return amount.setScale(0, RoundingMode.UNNECESSARY).toPlainString();
    }

    // Solo los campos que se usan de la respuesta de POST /v1/orders.
    record OrderResponse(String id, @JsonProperty("checkout_url") String checkoutUrl) {
    }

    // Solo el código de cada error de la respuesta de error.
    record ErrorResponse(List<ErrorItem> errors) {
    }

    record ErrorItem(String code) {
    }
}
