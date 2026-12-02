package com.floralshop.backend.payment.infra.adapter.in.mercadopago;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import com.floralshop.backend.payment.application.port.out.NotificationRejection;
import com.floralshop.backend.payment.infra.adapter.in.web.IncomingNotification;
import com.floralshop.backend.payment.infra.adapter.in.web.NotificationVerification;
import com.floralshop.backend.payment.infra.adapter.in.web.NotificationVerification.Accepted;
import com.floralshop.backend.payment.infra.adapter.in.web.NotificationVerification.AcceptedWithoutReference;
import com.floralshop.backend.payment.infra.adapter.in.web.NotificationVerification.Rejected;
import com.floralshop.backend.payment.infra.adapter.out.mercadopago.MercadoPagoProperties;

// La firma de los avisos de Mercado Pago, sin Spring (ADR 0016, D.4, paso 1; H, V8; decisión 6 del paso 4, nivel 1).
// LAS FIRMAS DE ESTA PRUEBA NO SE CALCULAN EN JAVA: se calcularon una vez aparte, con Python, usando la misma fórmula
// que dio "FIRMA VÁLIDA" contra los avisos reales del sandbox el 2026-11-23, y se copiaron aquí. Si se calcularan con
// el mismo código que se prueba, un error compartido (por ejemplo, olvidar las minúsculas) pasaría la prueba.
// La clave, el id y el request-id son INVENTADOS (ADR 0002): nada de esto es real.
class MercadoPagoNotificationVerifierTest {

    private static final String SECRET = "clave-de-prueba-inventada-para-los-avisos";
    // Con letras, y con una I: en minúsculas tiene que ser "ord01testidinventado" también con el servidor en turco.
    private static final String ID = "ORD01TESTIDINVENTADO";
    private static final String REQUEST_ID = "4d3c2b1a-0000-4000-8000-000000000001";
    private static final String TS = "1795473342";

    // id:ord01testidinventado;request-id:4d3c2b1a-0000-4000-8000-000000000001;ts:1795473342;
    private static final String SIGNED_FULL = "cc0308bc3cff9703e333b25ea8fcbfb0e1dbdb74b1d1d958cc743d26c248fb33";
    // id:ORD01TESTIDINVENTADO;request-id:...;ts:1795473342; (el id en MAYÚSCULAS: no es como firma Mercado Pago)
    private static final String SIGNED_UPPERCASE = "b03b0a0245ea7aa2136371b24d5e9d5e36e626a5f9bed3558ed313445411c962";
    // id:ord01testidinventado;ts:1795473342; (sin x-request-id)
    private static final String SIGNED_WITHOUT_REQUEST_ID =
            "1cb79fc624ecfed98a809a7be2c25b7fb28ebf2341172b481fba2723fb6187ed";
    // request-id:4d3c2b1a-0000-4000-8000-000000000001;ts:1795473342; (sin data.id)
    private static final String SIGNED_WITHOUT_ID = "86f9ee7ceec8eb8aa59659ef163aafded4c9345aa72473ef51674e9100d2d300";
    // id:123456789;request-id:4d3c2b1a-0000-4000-8000-000000000001;ts:1795473342; (un id solo de números)
    private static final String SIGNED_NUMERIC_ID = "7fbb682f0054e488807afe4ff49aa4d46727394a323a0553b057c0377d81525b";

    private static MercadoPagoProperties properties(String secret) {
        return new MercadoPagoProperties("APP_USR-inventado", secret, "https://api.mercadopago.com",
                "http://localhost:3000/pago/resultado", Duration.ofMinutes(15), Duration.ofSeconds(5),
                Duration.ofSeconds(15), Duration.ofSeconds(3), Duration.ofSeconds(8));
    }

    private final MercadoPagoNotificationVerifier verifier = new MercadoPagoNotificationVerifier(properties(SECRET));

    // Un aviso como los del sandbox: data.id y type en la dirección; x-request-id y x-signature en los encabezados.
    private static Notice notice() {
        return new Notice().param("data.id", ID).param("type", "order").header("x-request-id", REQUEST_ID);
    }

    private static String signature(String ts, String v1) {
        return "ts=" + ts + ",v1=" + v1;
    }

    private NotificationVerification verify(Notice notice) {
        return verifier.verify(notice.build());
    }

    @Test
    void theProviderIsMercadoPago() {
        assertThat(verifier.provider()).isEqualTo("mercadopago");
    }

    // La regla de las minúsculas, y la otra trampa: a quien llama le llega el id TAL CUAL, en mayúsculas, porque así
    // se guardó la referencia al crear el cobro (decisión 2).
    @Test
    void aValidSignatureGivesTheReferenceAsItArrived() {
        NotificationVerification result = verify(notice().header("x-signature", signature(TS, SIGNED_FULL)));

        assertThat(result).isEqualTo(new Accepted(ID));
    }

    // La prueba al revés: una firma hecha con el id en mayúsculas NO pasa. Sin esta, un verificador que aceptara las
    // dos formas pasaría la prueba de arriba.
    @Test
    void aSignatureOverTheUppercaseIdIsRejected() {
        NotificationVerification result = verify(notice().header("x-signature", signature(TS, SIGNED_UPPERCASE)));

        assertThat(result).isEqualTo(new Rejected(NotificationRejection.SIGNATURE_MISMATCH, ID, TS, true));
    }

    // En turco, "I".toLowerCase() es una i sin punto: con el idioma del servidor, ninguna firma con una I coincidiría.
    @Test
    void theLowercaseDoesNotDependOnTheServerLanguage() {
        Locale before = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));

            NotificationVerification result = verify(notice().header("x-signature", signature(TS, SIGNED_FULL)));

            assertThat(result).isEqualTo(new Accepted(ID));
        } finally {
            Locale.setDefault(before);
        }
    }

    // Regla documentada de Mercado Pago: si un valor no viene, se quita de lo firmado (decisión 2, A').
    @Test
    void withoutRequestIdThatPartIsLeftOutOfTheSignedText() {
        Notice notice = new Notice().param("data.id", ID)
                .header("x-signature", signature(TS, SIGNED_WITHOUT_REQUEST_ID));

        assertThat(verify(notice)).isEqualTo(new Accepted(ID));
    }

    // Y se quita de verdad: la firma completa no sirve si el aviso llegó sin x-request-id.
    @Test
    void withoutRequestIdTheFullSignatureDoesNotMatch() {
        Notice notice = new Notice().param("data.id", ID).header("x-signature", signature(TS, SIGNED_FULL));

        assertThat(verify(notice)).isEqualTo(new Rejected(NotificationRejection.SIGNATURE_MISMATCH, ID, TS, false));
    }

    // Un x-request-id vacío cuenta como que no vino: se quita de lo firmado, y la línea del log dice "no".
    @Test
    void anEmptyRequestIdCountsAsMissing() {
        Notice valid = new Notice().param("data.id", ID).header("x-request-id", "  ")
                .header("x-signature", signature(TS, SIGNED_WITHOUT_REQUEST_ID));
        Notice invalid = new Notice().param("data.id", ID).header("x-request-id", "")
                .header("x-signature", signature(TS, SIGNED_UPPERCASE));

        assertThat(verify(valid)).isEqualTo(new Accepted(ID));
        assertThat(verify(invalid)).isEqualTo(new Rejected(NotificationRejection.SIGNATURE_MISMATCH, ID, TS, false));
    }

    // El verificador no mira el tema (type no va firmado; decisión 3): un aviso de otro tema, con un id solo de
    // números como el de la simulación de pagos del panel, pasa igual. Qué hacer con él lo decide el procesamiento
    // (terminará como referencia desconocida).
    @Test
    void anotherTopicIsNotFilteredHere() {
        Notice notice = new Notice().param("data.id", "123456789").param("type", "payment")
                .header("x-request-id", REQUEST_ID).header("x-signature", signature(TS, SIGNED_NUMERIC_ID));

        assertThat(verify(notice)).isEqualTo(new Accepted("123456789"));
    }

    // Con la firma correcta pero sin data.id no hay nada que procesar, y no es un problema de firma (decisión 3).
    @Test
    void aSignedNoticeWithoutIdIsAcceptedWithoutReference() {
        Notice notice = new Notice().header("x-request-id", REQUEST_ID)
                .header("x-signature", signature(TS, SIGNED_WITHOUT_ID));

        assertThat(verify(notice)).isEqualTo(new AcceptedWithoutReference());
    }

    // Un data.id vacío cuenta como que no vino.
    @Test
    void anEmptyIdCountsAsMissing() {
        Notice notice = new Notice().param("data.id", "").header("x-request-id", REQUEST_ID)
                .header("x-signature", signature(TS, SIGNED_WITHOUT_ID));

        assertThat(verify(notice)).isEqualTo(new AcceptedWithoutReference());
    }

    @Test
    void anotherSecretDoesNotMatch() {
        MercadoPagoNotificationVerifier other = new MercadoPagoNotificationVerifier(properties("otra-clave"));

        NotificationVerification result = other.verify(notice().header("x-signature", signature(TS, SIGNED_FULL))
                .build());

        assertThat(result).isEqualTo(new Rejected(NotificationRejection.SIGNATURE_MISMATCH, ID, TS, true));
    }

    // La clave se lee sin los espacios de los extremos (un espacio al final del .env quedaría dentro).
    @Test
    void theSecretIsReadWithoutSurroundingSpaces() {
        MercadoPagoNotificationVerifier spaced = new MercadoPagoNotificationVerifier(properties("  " + SECRET + " \t"));

        NotificationVerification result = spaced.verify(notice().header("x-signature", signature(TS, SIGNED_FULL))
                .build());

        assertThat(result).isEqualTo(new Accepted(ID));
    }

    // Lo que no cambia la firma: espacios alrededor de las partes, una parte desconocida, la firma en mayúsculas y el
    // nombre del encabezado en otra caja.
    @Test
    void harmlessVariationsOfTheHeaderStillPass() {
        // La coma doble va en medio: Java ya descarta sola la parte vacía del final, y esa no prueba nada.
        String header = " ts = " + TS + " ,, v1=" + SIGNED_FULL.toUpperCase(Locale.ROOT) + ",v2=algo-futuro,";
        Notice notice = new Notice().param("data.id", ID).header("X-Request-Id", REQUEST_ID)
                .header("X-Signature", header);

        assertThat(verify(notice)).isEqualTo(new Accepted(ID));
    }

    @Test
    void withoutSecretEverythingIsRejected() {
        MercadoPagoNotificationVerifier withoutSecret = new MercadoPagoNotificationVerifier(properties(null));

        NotificationVerification result = withoutSecret.verify(notice()
                .header("x-signature", signature(TS, SIGNED_FULL)).build());

        assertThat(result).isEqualTo(new Rejected(NotificationRejection.NO_SECRET, ID, TS, true));
    }

    @Test
    void withoutSignatureItIsRejected() {
        assertThat(verify(notice())).isEqualTo(new Rejected(NotificationRejection.MISSING_SIGNATURE, ID, null, true));
        assertThat(verify(notice().header("x-signature", "  ")))
                .isEqualTo(new Rejected(NotificationRejection.MISSING_SIGNATURE, ID, null, true));
    }

    // Un data.id repetido: no se sabe cuál es el firmado. Aunque uno de los dos sea el bueno.
    @Test
    void aRepeatedIdIsRejected() {
        Notice notice = notice().param("data.id", "ORDOTRO").header("x-signature", signature(TS, SIGNED_FULL));

        assertThat(verify(notice)).isEqualTo(new Rejected(NotificationRejection.REPEATED_REFERENCE, ID, TS, true));
    }

    @Test
    void aRepeatedSignatureHeaderIsMalformed() {
        Notice notice = notice().header("x-signature", signature(TS, SIGNED_FULL))
                .header("x-signature", signature(TS, SIGNED_FULL));

        assertThat(verify(notice)).isEqualTo(new Rejected(NotificationRejection.MALFORMED_SIGNATURE, ID, null, true));
    }

    @Test
    void aRepeatedRequestIdIsMalformed() {
        Notice notice = notice().header("x-request-id", "otra-peticion")
                .header("x-signature", signature(TS, SIGNED_FULL));

        assertThat(verify(notice)).isEqualTo(new Rejected(NotificationRejection.MALFORMED_SIGNATURE, ID, TS, true));
    }

    @Test
    void aBrokenSignatureHeaderIsMalformed() {
        assertMalformed("basura");
        assertMalformed("ts=" + TS);
        assertMalformed("v1=" + SIGNED_FULL);
        assertMalformed("ts=,v1=" + SIGNED_FULL);
        assertMalformed("ts=" + TS + ",v1=");
        assertMalformed("ts=" + TS + ",v1=zz" + SIGNED_FULL.substring(2));
        assertMalformed("ts=" + TS + ",v1=" + SIGNED_FULL.substring(1));
        assertMalformed("ts=" + TS + ",v1=" + SIGNED_FULL + "00");
        assertMalformed("ts=" + TS + ",ts=" + TS + ",v1=" + SIGNED_FULL);
        assertMalformed("=" + TS + ",v1=" + SIGNED_FULL);
        // Una parte sin "=" rompe el encabezado aunque la firma sea la buena.
        assertMalformed("ts=" + TS + ",basura,v1=" + SIGNED_FULL);
    }

    private void assertMalformed(String header) {
        NotificationVerification result = verify(notice().header("x-signature", header));

        assertThat(result).as(header).isInstanceOf(Rejected.class);
        assertThat(((Rejected) result).reason()).as(header).isEqualTo(NotificationRejection.MALFORMED_SIGNATURE);
    }

    // Lo que va a la línea del log: la referencia y la hora tal como llegaron, y si vino x-request-id.
    @Test
    void aRejectionCarriesWhatTheLogNeeds() {
        Notice notice = new Notice().param("data.id", "ORD\nraro").header("x-signature", signature("123", SIGNED_FULL));

        assertThat(verify(notice))
                .isEqualTo(new Rejected(NotificationRejection.SIGNATURE_MISMATCH, "ORD\nraro", "123", false));
    }

    // Un aviso armado a mano, con valores repetibles.
    private static final class Notice {
        private final HttpHeaders headers = new HttpHeaders();
        private final MultiValueMap<String, String> params = new LinkedMultiValueMap<>();

        Notice header(String name, String value) {
            headers.add(name, value);
            return this;
        }

        Notice param(String name, String value) {
            params.add(name, value);
            return this;
        }

        IncomingNotification build() {
            return new IncomingNotification(headers, params);
        }
    }
}
