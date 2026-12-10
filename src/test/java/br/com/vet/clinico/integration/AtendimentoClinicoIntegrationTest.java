package br.com.vet.clinico.integration;

import br.com.vet.clinico.application.event.AtendimentoEventPublisher;
import br.com.vet.clinico.application.exception.BusinessException;
import br.com.vet.clinico.domain.enums.TipoItemCatalogo;
import br.com.vet.clinico.domain.model.CatalogoItem;
import br.com.vet.clinico.domain.model.Medicamento;
import br.com.vet.clinico.domain.repository.CatalogoItemRepository;
import br.com.vet.clinico.domain.repository.MedicamentoRepository;
import br.com.vet.clinico.infrastructure.integration.AgendamentoClient;
import br.com.vet.clinico.infrastructure.integration.IdentidadeClient;
import com.jayway.jsonpath.JsonPath;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.crypto.SecretKey;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integração 2: AtendimentoController + AtendimentoService +
 * PrescricaoService/PrescricaoPdfGenerator + ItemAtendimentoService +
 * ValorAtendimentoService + repositórios JPA + migrations Flyway + PostgreSQL
 * real (Testcontainers).
 *
 * <p>Ficam fora apenas as fronteiras de rede: o cliente do
 * vet-agendamento-service (consulta do agendamento e notificação de status), o
 * cliente do vet-identidade-service e o publicador RabbitMQ, todos substituídos
 * por stubs/mocks locais.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AtendimentoClinicoIntegrationTest {

    private static final String JWT_SECRET = "chave-de-teste-integracao-maisvet-clinico-0123456789";
    private static final long USUARIO_ID = 7L;
    private static final long VETERINARIO_ID = 10L;
    private static final long AGENDAMENTO_ID = 20L;
    private static final long ANIMAL_ID = 5L;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("vet_clinico")
            .withUsername("vet")
            .withPassword("vet");

    @DynamicPropertySource
    static void configurarInfraestrutura(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("jwt.secret", () -> JWT_SECRET);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CatalogoItemRepository catalogoItemRepository;

    @Autowired
    private MedicamentoRepository medicamentoRepository;

    @MockitoBean
    private IdentidadeClient identidadeClient;

    @MockitoBean
    private AgendamentoClient agendamentoClient;

    @MockitoBean
    private AtendimentoEventPublisher eventPublisher;

    private String token;
    private Long servicoId;
    private Long procedimentoId;
    private Long medicamentoId;

    @BeforeEach
    void prepararCenario() {
        jdbcTemplate.execute("DELETE FROM item_prescricao");
        jdbcTemplate.execute("DELETE FROM prescricao");
        jdbcTemplate.execute("DELETE FROM item_atendimento");
        jdbcTemplate.execute("DELETE FROM pagamento");
        jdbcTemplate.execute("DELETE FROM atendimento");
        jdbcTemplate.execute("DELETE FROM catalogo_item");
        jdbcTemplate.execute("DELETE FROM medicamento");

        // Fronteira com o vet-identidade-service: usuário 7 é o veterinário 10.
        when(identidadeClient.buscarVeterinarioId(USUARIO_ID)).thenReturn(Optional.of(VETERINARIO_ID));
        // Fronteira com o vet-agendamento-service: agendamento 20 em espera, do veterinário 10.
        when(agendamentoClient.validarInicioAtendimento(AGENDAMENTO_ID, ANIMAL_ID, VETERINARIO_ID))
                .thenReturn(VETERINARIO_ID);

        token = token();

        servicoId = salvarCatalogo("Consulta Geral", TipoItemCatalogo.SERVICO, "100.00");
        procedimentoId = salvarCatalogo("Aplicação de Vacina", TipoItemCatalogo.PROCEDIMENTO, "50.00");
        medicamentoId = salvarMedicamento("Antibiótico X", "30.00");
    }

    @Test
    @DisplayName("Fluxo completo: abertura, itens com recálculo, prescrição única com PDF e finalização")
    void fluxoCompletoDoAtendimento() throws Exception {
        // Passo 2: abertura do atendimento a partir do agendamento em espera
        MvcResult iniciado = mockMvc.perform(post("/api/v1/atendimentos/iniciar")
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "agendamentoId": %d,
                                  "animalId": %d,
                                  "pesoKg": 12.50,
                                  "servicoId": %d
                                }
                                """.formatted(AGENDAMENTO_ID, ANIMAL_ID, servicoId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("EM_ANDAMENTO"))
                .andExpect(jsonPath("$.veterinarioId").value(VETERINARIO_ID))
                .andExpect(jsonPath("$.valorBase").value(100.00))
                .andExpect(jsonPath("$.valorTotal").value(100.00))
                .andExpect(jsonPath("$.iniciadoEm").isNotEmpty())
                .andReturn();

        long atendimentoId = idDoCorpo(iniciado);

        // Passo 3: lançar procedimento e 2 unidades do medicamento, depois remover o procedimento
        MvcResult itemProcedimento = mockMvc.perform(post("/api/v1/atendimentos/{id}/itens", atendimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"tipo": "CATALOGO_ITEM", "referenciaId": %d, "quantidade": 1}
                                """.formatted(procedimentoId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.nomeItem").value("Aplicação de Vacina"))
                .andExpect(jsonPath("$.valorTotal").value(50.00))
                .andReturn();

        long itemProcedimentoId = idDoCorpo(itemProcedimento);

        mockMvc.perform(post("/api/v1/atendimentos/{id}/itens", atendimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"tipo": "MEDICAMENTO", "referenciaId": %d, "quantidade": 2}
                                """.formatted(medicamentoId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.valorTotal").value(60.00));

        mockMvc.perform(get("/api/v1/atendimentos/{id}", atendimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valorTotal").value(210.00));

        assertThat(valorTotalNoBanco(atendimentoId)).isEqualByComparingTo("210.00");

        mockMvc.perform(delete("/api/v1/atendimentos/{id}/itens/{itemId}", atendimentoId, itemProcedimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer()))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/atendimentos/{id}", atendimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valorTotal").value(160.00));

        assertThat(valorTotalNoBanco(atendimentoId)).isEqualByComparingTo("160.00");

        // Passo 4: prescrição única e PDF válido
        String prescricao = """
                {
                  "dataEmissao": "%s",
                  "orientacoesGerais": "Manter repouso por 7 dias",
                  "itens": [
                    {
                      "medicamentoId": %d,
                      "dosagemConcentracao": "50 mg",
                      "posologia": "1 comprimido a cada 12 horas",
                      "duracaoTratamento": "7 dias",
                      "viaAdministracao": "Oral"
                    }
                  ]
                }
                """.formatted(LocalDate.now(), medicamentoId);

        mockMvc.perform(post("/api/v1/atendimentos/{id}/prescricao", atendimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(prescricao))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.itens.length()").value(1))
                .andExpect(jsonPath("$.itens[0].nomeMedicamento").value("Antibiótico X"));

        mockMvc.perform(post("/api/v1/atendimentos/{id}/prescricao", atendimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(prescricao))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Atendimento já possui prescrição ativa"));

        MvcResult pdf = mockMvc.perform(get("/api/v1/atendimentos/{id}/prescricao/pdf", atendimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer()))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentType())
                        .isEqualTo(MediaType.APPLICATION_PDF_VALUE))
                .andReturn();

        byte[] bytesPdf = pdf.getResponse().getContentAsByteArray();
        assertThat(bytesPdf.length).isGreaterThan(0);
        assertThat(new String(bytesPdf, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("%PDF");

        // Passo 5: finalização incompleta é rejeitada e, após preenchimento, encerra o atendimento
        mockMvc.perform(post("/api/v1/atendimentos/{id}/finalizar", atendimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message")
                        .value("Queixa ou sintomas é obrigatório para finalizar o atendimento"));

        mockMvc.perform(patch("/api/v1/atendimentos/{id}", atendimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "queixaSintomas": "Apatia e falta de apetite",
                                  "diagnostico": "Infecção bacteriana",
                                  "tratamento": "Antibiótico X por 7 dias"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.diagnostico").value("Infecção bacteriana"));

        mockMvc.perform(post("/api/v1/atendimentos/{id}/finalizar", atendimentoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FINALIZADO"))
                .andExpect(jsonPath("$.finalizadoEm").isNotEmpty())
                .andExpect(jsonPath("$.valorTotal").value(160.00));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM atendimento WHERE id = ?", String.class, atendimentoId))
                .isEqualTo("FINALIZADO");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT finalizado_em FROM atendimento WHERE id = ?", Object.class, atendimentoId))
                .isNotNull();

        // A finalização notifica o serviço de agendamento (RN09/RN10)
        verify(agendamentoClient).alterarStatus(AGENDAMENTO_ID, "ATENDIMENTO_REALIZADO");
        verify(eventPublisher).publicarFinalizado(any());
    }

    @Test
    @DisplayName("Segundo atendimento ativo para o mesmo agendamento retorna 409")
    void deveBloquearAtendimentoDuplicadoParaOMesmoAgendamento() throws Exception {
        mockMvc.perform(post("/api/v1/atendimentos/iniciar")
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(iniciarRequest()))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/atendimentos/iniciar")
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(iniciarRequest()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("Já existe um atendimento ativo para o agendamento informado"));

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM atendimento", Integer.class))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("Agendamento fora de AGUARDANDO_ATENDIMENTO impede o início (400)")
    void deveRejeitarInicioQuandoAgendamentoNaoEstaEmEspera() throws Exception {
        when(agendamentoClient.validarInicioAtendimento(AGENDAMENTO_ID, ANIMAL_ID, VETERINARIO_ID))
                .thenThrow(new BusinessException(
                        "O agendamento precisa estar com check-in realizado (AGUARDANDO_ATENDIMENTO) para iniciar o atendimento"));

        mockMvc.perform(post("/api/v1/atendimentos/iniciar")
                        .header(HttpHeaders.AUTHORIZATION, bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(iniciarRequest()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message")
                        .value("O agendamento precisa estar com check-in realizado (AGUARDANDO_ATENDIMENTO) para iniciar o atendimento"));

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM atendimento", Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("Requisição sem JWT é barrada pelo filtro de segurança com 401")
    void deveExigirTokenJwt() throws Exception {
        mockMvc.perform(post("/api/v1/atendimentos/iniciar")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(iniciarRequest()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM atendimento", Integer.class))
                .isZero();
    }

    private String iniciarRequest() {
        return """
                {
                  "agendamentoId": %d,
                  "animalId": %d,
                  "pesoKg": 12.50,
                  "servicoId": %d
                }
                """.formatted(AGENDAMENTO_ID, ANIMAL_ID, servicoId);
    }

    private Long salvarCatalogo(String nome, TipoItemCatalogo tipo, String valor) {
        CatalogoItem item = new CatalogoItem();
        item.setNome(nome);
        item.setTipo(tipo);
        item.setValorBase(new BigDecimal(valor));
        return catalogoItemRepository.save(item).getId();
    }

    private Long salvarMedicamento(String nome, String valor) {
        Medicamento medicamento = new Medicamento();
        medicamento.setNome(nome);
        medicamento.setValorBase(new BigDecimal(valor));
        return medicamentoRepository.save(medicamento).getId();
    }

    private BigDecimal valorTotalNoBanco(long atendimentoId) {
        return jdbcTemplate.queryForObject(
                "SELECT valor_total FROM atendimento WHERE id = ?", BigDecimal.class, atendimentoId);
    }

    private long idDoCorpo(MvcResult result) throws Exception {
        Number id = JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id");
        return id.longValue();
    }

    private String bearer() {
        return "Bearer " + token;
    }

    private String token() {
        SecretKey chave = Keys.hmacShaKeyFor(JWT_SECRET.getBytes(StandardCharsets.UTF_8));
        return Jwts.builder()
                .subject("veterinario@maisvet.com")
                .claim("usuarioId", USUARIO_ID)
                .claim("roles", List.of("VETERINARIO"))
                .claim("type", "access")
                .issuedAt(new Date())
                .expiration(Date.from(java.time.Instant.now().plus(2, ChronoUnit.HOURS)))
                .signWith(chave, Jwts.SIG.HS256)
                .compact();
    }
}
