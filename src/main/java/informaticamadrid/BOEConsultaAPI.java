package informaticamadrid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class BOEConsultaAPI {

    private static final String BOE_API_BASE = "https://www.boe.es/datosabiertos/api/boe/sumario/";
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ZoneId MADRID_ZONE = ZoneId.of("Europe/Madrid");
    private static final DateTimeFormatter FORMATO_API = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter FORMATO_ES = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter FORMATO_HORA = DateTimeFormatter.ofPattern("dd/MM/yyyy - HH:mm 'h'");

    public record OfertaBOE(
            String organismo,
            String descripcion,
            String ambito,
            String urlPdf
    ) {}

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));

        Javalin app = Javalin.create(config -> {
            config.http.defaultContentType = "text/html; charset=UTF-8";
        }).start(port);

        app.get("/", ctx -> {
            String puestoParam = ctx.queryParam("puesto");
            String ccaaParam = ctx.queryParam("ccaa");
            String fechaParam = ctx.queryParam("fecha");

            String puestoBusqueda = (puestoParam == null || puestoParam.isBlank())
                    ? "Técnico Auxiliar de Informática"
                    : puestoParam.trim();

            String ccaaSeleccionada = (ccaaParam == null || ccaaParam.isBlank())
                    ? "TODAS"
                    : ccaaParam.trim();

            LocalDate fechaConsulta = resolverFecha(fechaParam);
            String fechaInputHtml = (fechaParam != null && !fechaParam.isBlank())
                    ? fechaConsulta.toString()
                    : "";

            List<OfertaBOE> resultados = new ArrayList<>();
            String mensajeError = null;

            try {
                resultados = consultarBOE(fechaConsulta, puestoBusqueda, ccaaSeleccionada);
            } catch (Exception e) {
                mensajeError = "No hay boletín publicado para el " + fechaConsulta.format(FORMATO_ES)
                        + " (puede ser domingo/festivo o aún no haberse publicado).";
            }

            String horaSync = LocalDateTime.now(MADRID_ZONE).format(FORMATO_HORA);
            ctx.html(generarHTML(
                    puestoParam == null ? "" : puestoParam,
                    puestoBusqueda,
                    ccaaSeleccionada,
                    fechaInputHtml,
                    fechaConsulta,
                    horaSync,
                    resultados,
                    mensajeError
            ));
        });
    }

    private static LocalDate resolverFecha(String fechaParam) {
        if (fechaParam != null && !fechaParam.isBlank()) {
            try {
                return LocalDate.parse(fechaParam.trim());
            } catch (Exception ignored) {
            }
        }
        LocalDate hoy = LocalDate.now(MADRID_ZONE);
        if (hoy.getDayOfWeek().getValue() == 7) {
            return hoy.minusDays(1);
        }
        return hoy;
    }

    private static List<OfertaBOE> consultarBOE(LocalDate fecha, String puesto, String ccaa) throws Exception {
        String url = BOE_API_BASE + fecha.format(FORMATO_API);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0 (BuscadorBOE-Educativo)")
                .GET()
                .build();

        HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            throw new RuntimeException("HTTP " + response.statusCode());
        }

        JsonNode root = MAPPER.readTree(response.body());
        JsonNode diarios = getNodes(root.path("data").path("sumario").path("diario"));

        List<OfertaBOE> ofertas = new ArrayList<>();
        boolean mostrarTodo = puesto.equals("*") || puesto.equalsIgnoreCase("todas") || puesto.equalsIgnoreCase("todos");
        String puestoNorm = normalizar(puesto);

        for (JsonNode diario : diarios) {
            for (JsonNode seccion : getNodes(diario.path("seccion"))) {
                String codigoSeccion = seccion.path("codigo").asText("");
                if (!codigoSeccion.equals("2B") && !codigoSeccion.equals("2A")) {
                    continue;
                }

                for (JsonNode departamento : getNodes(seccion.path("departamento"))) {
                    String nombreDepto = departamento.path("nombre").asText("Administración General");

                    for (JsonNode epigrafe : getNodes(departamento.path("epigrafe"))) {
                        procesarItems(epigrafe.path("item"), nombreDepto, puestoNorm, mostrarTodo, ccaa, ofertas);
                    }
                    procesarItems(departamento.path("item"), nombreDepto, puestoNorm, mostrarTodo, ccaa, ofertas);
                }
            }
        }
        return ofertas;
    }

    private static void procesarItems(JsonNode itemNode, String departamento, String puestoNorm,
                                      boolean mostrarTodo, String ccaa, List<OfertaBOE> ofertas) {
        for (JsonNode item : getNodes(itemNode)) {
            String titulo = item.path("titulo").asText("");
            if (titulo.isBlank()) continue;

            String pdfUrl = item.path("url_pdf").path("texto").asText("");
            if (pdfUrl.isBlank()) {
                pdfUrl = item.path("url_html").asText("#");
            } else if (pdfUrl.startsWith("/")) {
                pdfUrl = "https://www.boe.es" + pdfUrl;
            }

            String textoCompletoNorm = normalizar(departamento + " " + titulo);

            if (!mostrarTodo && !coincideBusqueda(textoCompletoNorm, puestoNorm)) {
                continue;
            }

            String ambitoDetectado = detectarAmbito(departamento, titulo);

            if (!ccaa.equalsIgnoreCase("TODAS")) {
                String ccaaNorm = normalizar(ccaa);
                if (!normalizar(ambitoDetectado).contains(ccaaNorm) && !textoCompletoNorm.contains(ccaaNorm)) {
                    continue;
                }
            }

            ofertas.add(new OfertaBOE(departamento, titulo, ambitoDetectado, pdfUrl));
        }
    }

    private static boolean coincideBusqueda(String textoNorm, String consultaNorm) {
        if (textoNorm.contains(consultaNorm)) {
            return true;
        }
        String[] palabras = consultaNorm.split("\\s+");
        int coincidencias = 0;
        int palabrasSignificativas = 0;

        for (String palabra : palabras) {
            if (palabra.length() <= 2) continue;
            palabrasSignificativas++;
            String raiz = palabra.endsWith("s") && palabra.length() > 4
                    ? palabra.substring(0, palabra.length() - 1)
                    : palabra;
            if (textoNorm.contains(raiz)) {
                coincidencias++;
            }
        }
        return palabrasSignificativas > 0 && coincidencias == palabrasSignificativas;
    }

    private static String normalizar(String texto) {
        if (texto == null) return "";
        String sinAcentos = Normalizer.normalize(texto, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
        return sinAcentos.toLowerCase(Locale.ROOT).trim();
    }

    private static List<JsonNode> getNodes(JsonNode node) {
        List<JsonNode> list = new ArrayList<>();
        if (node == null || node.isMissingNode() || node.isNull()) {
            return list;
        }
        if (node.isArray()) {
            node.forEach(list::add);
        } else {
            list.add(node);
        }
        return list;
    }

    private static String detectarAmbito(String departamento, String titulo) {
        String txt = normalizar(departamento + " " + titulo);
        if (txt.contains("madrid")) return "Comunidad de Madrid";
        if (txt.contains("cataluna") || txt.contains("barcelona") || txt.contains("girona") || txt.contains("lleida") || txt.contains("tarragona")) return "Cataluña";
        if (txt.contains("andalucia") || txt.contains("sevilla")
