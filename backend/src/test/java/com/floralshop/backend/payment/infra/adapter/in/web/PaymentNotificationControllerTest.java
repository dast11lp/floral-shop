package com.floralshop.backend.payment.infra.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.server.ResponseStatusException;

import com.floralshop.backend.ordering.domain.exception.OrderNotFoundException;
import com.floralshop.backend.payment.application.port.out.PaymentIncidents;
import com.floralshop.backend.payment.application.service.ResolvePaymentService;
import com.floralshop.backend.payment.infra.adapter.in.web.NotificationVerification.Accepted;

// La recepción del aviso con el coordinador simulado (ADR 0016, F, "El paso 4", decisión 6, nivel 3; tanda 2): solo
// lo que no se puede provocar desde afuera, es decir, lo que falla por dentro y un error de quien llama que traiga su
// 4xx (decisión 5). Es una excepción a "simular solo la pasarela", como en la tanda 5. El verificador también es de
// mentira: la firma ya la prueban los niveles 1 y 2.
@WebMvcTest(PaymentNotificationController.class)
@Import(PaymentNotificationControllerTest.Verifiers.class)
@ExtendWith(OutputCaptureExtension.class)
class PaymentNotificationControllerTest {

    private static final String PATH = "/api/v1/payment-notifications/testpay?data.id=REF01";
    private static final String ERROR_LINE = "Error operativo: falló por dentro el procesamiento de un aviso de pago";

    // Un verificador que responde lo que diga cada prueba.
    static final class FakeVerifier implements NotificationVerifier {

        Function<IncomingNotification, NotificationVerification> answer;

        @Override
        public String provider() {
            return "testpay";
        }

        @Override
        public NotificationVerification verify(IncomingNotification notification) {
            return answer.apply(notification);
        }
    }

    @TestConfiguration
    static class Verifiers {

        @Bean
        FakeVerifier fakeVerifier() {
            return new FakeVerifier();
        }
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    FakeVerifier verifier;

    @MockitoBean
    ResolvePaymentService coordinator;

    @MockitoBean
    PaymentIncidents incidents;

    @BeforeEach
    void accept() {
        verifier.answer = notification -> new Accepted("REF01");
    }

    private ResultActions send() throws Exception {
        return mockMvc.perform(post(PATH));
    }

    // La línea del manejador sale una sola vez, con el nivel ERROR en esa misma línea, seguida del error completo
    // (su clase y su mensaje); el manejador global no escribe la suya.
    private static void assertErrorLine(CapturedOutput output, String exception) {
        List<String> lines = output.getAll().lines().filter(line -> line.contains(ERROR_LINE)).toList();
        assertThat(lines).singleElement().asString().contains(" ERROR ");
        assertThat(output.getAll()).contains(exception).doesNotContain("Error no controlado");
    }

    // ---- Lo que falla por dentro: 503 sin cuerpo y una línea ERROR con el error completo ----

    @Test
    void aDatabaseFailureAnswers503AndLogsTheError(CapturedOutput output) throws Exception {
        when(coordinator.process("testpay", "REF01"))
                .thenThrow(new DataAccessResourceFailureException("la base no responde"));

        send().andExpect(status().isServiceUnavailable()).andExpect(content().string(""));

        assertErrorLine(output, "DataAccessResourceFailureException: la base no responde");
    }

    @Test
    void aProgrammingErrorAnswers503AndLogsTheError(CapturedOutput output) throws Exception {
        when(coordinator.process("testpay", "REF01")).thenThrow(new NullPointerException("un error de programación"));

        send().andExpect(status().isServiceUnavailable()).andExpect(content().string(""));

        assertErrorLine(output, "NullPointerException: un error de programación");
    }

    // Un error de programación del propio verificador: el único caso que llega aquí sin pasar la firma.
    @Test
    void aFailingVerifierAnswers503(CapturedOutput output) throws Exception {
        verifier.answer = notification -> {
            throw new IllegalStateException("el verificador falló");
        };

        send().andExpect(status().isServiceUnavailable()).andExpect(content().string(""));

        assertErrorLine(output, "IllegalStateException: el verificador falló");
        verifyNoInteractions(coordinator, incidents);
    }

    // Una excepción de iniciar un pago que llegara al aviso sigue siendo un error interno: el manejador de
    // PaymentController no cubre la recepción de avisos (respondería 404 con cuerpo).
    @Test
    void anExceptionOfPaymentStartIsStillAnInternalError(CapturedOutput output) throws Exception {
        when(coordinator.process("testpay", "REF01")).thenThrow(new OrderNotFoundException(55L));

        send().andExpect(status().isServiceUnavailable()).andExpect(content().string(""));

        assertErrorLine(output, "OrderNotFoundException: No existe el pedido con id 55");
    }

    // Un 5xx que traiga Spring no es culpa de quien llama: también 503 y su línea.
    @Test
    void aServerErrorResponseAnswers503(CapturedOutput output) throws Exception {
        when(coordinator.process("testpay", "REF01"))
                .thenThrow(new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "falla interna"));

        send().andExpect(status().isServiceUnavailable()).andExpect(content().string(""));

        assertErrorLine(output, "ResponseStatusException: 500 INTERNAL_SERVER_ERROR \"falla interna\"");
    }

    // ---- Un error de quien llama conserva su 4xx, sin cuerpo y sin línea ----

    @Test
    void aClientErrorKeepsIts4xx(CapturedOutput output) throws Exception {
        when(coordinator.process("testpay", "REF01"))
                .thenThrow(new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "dato inválido"));

        send().andExpect(status().isUnprocessableContent()).andExpect(content().string(""));

        assertThat(output).doesNotContain(ERROR_LINE).doesNotContain("Error no controlado");
    }

    // ---- Al arrancar ----

    // Dos verificadores de la misma pasarela son un error de programación: no arranca.
    @Test
    void twoVerifiersOfTheSameProviderDoNotStart() {
        assertThatThrownBy(() -> new PaymentNotificationController(List.of(new FakeVerifier(), new FakeVerifier()),
                coordinator, incidents))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("testpay");
    }
}
