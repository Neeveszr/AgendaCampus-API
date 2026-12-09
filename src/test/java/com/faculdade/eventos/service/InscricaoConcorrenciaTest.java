package com.faculdade.eventos.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.faculdade.eventos.dto.EventoRequest;
import com.faculdade.eventos.dto.EventoResponse;
import com.faculdade.eventos.dto.InscricaoRequest;
import com.faculdade.eventos.dto.ParticipanteRequest;
import com.faculdade.eventos.exception.ConflitoException;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Prova que o bloqueio do evento (SELECT ... FOR UPDATE) impede passar da capacidade
 * quando várias inscrições chegam ao mesmo tempo.
 *
 * Usa um PostgreSQL real embutido (sem Docker), com as mesmas migrações do Flyway.
 */
@SpringBootTest
class InscricaoConcorrenciaTest {

    private static final EmbeddedPostgres POSTGRES = iniciarPostgres();

    @Autowired
    private EventoService eventoService;

    @Autowired
    private ParticipanteService participanteService;

    @Autowired
    private InscricaoService inscricaoService;

    @DynamicPropertySource
    static void configurarBanco(DynamicPropertyRegistry registro) {
        registro.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl("postgres", "postgres"));
        registro.add("spring.datasource.username", () -> "postgres");
        registro.add("spring.datasource.password", () -> "");
        // Mais conexões que o padrão, para as threads disputarem de fato o mesmo evento.
        registro.add("spring.datasource.hikari.maximum-pool-size", () -> "20");
    }

    @AfterAll
    static void pararPostgres() throws IOException {
        POSTGRES.close();
    }

    @Test
    void inscricoesSimultaneasNaoPassamDaUnicaVaga() throws Exception {
        Resultado resultado = disputarVagas(1, 20);

        assertThat(resultado.sucessos()).isEqualTo(1);
        assertThat(resultado.semVaga()).isEqualTo(19);
        assertThat(resultado.outrosErros()).isEmpty();
        assertThat(resultado.evento().vagasDisponiveis()).isZero();
    }

    @Test
    void inscricoesSimultaneasPreenchemExatamenteACapacidade() throws Exception {
        Resultado resultado = disputarVagas(5, 30);

        assertThat(resultado.sucessos()).isEqualTo(5);
        assertThat(resultado.semVaga()).isEqualTo(25);
        assertThat(resultado.outrosErros()).isEmpty();
        assertThat(resultado.evento().vagasDisponiveis()).isZero();
    }

    /**
     * Cria um evento com a capacidade informada e dispara uma inscrição por participante,
     * todas liberadas no mesmo instante.
     */
    private Resultado disputarVagas(int capacidade, int participantes) throws Exception {
        OffsetDateTime agora = OffsetDateTime.now();
        Long eventoId = eventoService.cadastrar(new EventoRequest(
                "Evento concorrido", null, "Auditório",
                agora.plusDays(10), agora.plusDays(5), capacidade
        )).id();

        List<Long> participanteIds = new ArrayList<>();
        for (int i = 0; i < participantes; i++) {
            participanteIds.add(participanteService.cadastrar(new ParticipanteRequest(
                    "Participante " + i, UUID.randomUUID() + "@teste.com"
            )).id());
        }

        CountDownLatch largada = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(participantes);
        List<Future<?>> tentativas = new ArrayList<>();

        for (Long participanteId : participanteIds) {
            tentativas.add(threads.submit(() -> {
                largada.await();
                return inscricaoService.cadastrar(new InscricaoRequest(eventoId, participanteId));
            }));
        }

        largada.countDown();

        int sucessos = 0;
        int semVaga = 0;
        List<Throwable> outrosErros = new ArrayList<>();
        for (Future<?> tentativa : tentativas) {
            try {
                tentativa.get(30, TimeUnit.SECONDS);
                sucessos++;
            } catch (java.util.concurrent.ExecutionException e) {
                if (e.getCause() instanceof ConflitoException) {
                    semVaga++;
                } else {
                    outrosErros.add(e.getCause());
                }
            }
        }
        threads.shutdown();

        return new Resultado(sucessos, semVaga, outrosErros, eventoService.buscarPorId(eventoId));
    }

    private record Resultado(int sucessos, int semVaga, List<Throwable> outrosErros, EventoResponse evento) {
    }

    private static EmbeddedPostgres iniciarPostgres() {
        try {
            return EmbeddedPostgres.start();
        } catch (IOException e) {
            throw new IllegalStateException("Não foi possível iniciar o PostgreSQL embutido", e);
        }
    }
}
