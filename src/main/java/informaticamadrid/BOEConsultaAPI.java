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
if (txt.contains("andalucia") || txt.contains("sevilla") || txt.contains("malaga") || txt.contains("granada") || txt.contains("cordoba") || txt.contains("cadiz") || txt.contains("almeria") || txt.contains("jaen") || txt.contains("huelva")) return "Andalucía";
        if (txt.contains("valencia") || txt.contains("alicante") || txt.contains("castellon")) return "Comunitat Valenciana";
        if (txt.contains("galicia") || txt.contains("coruna") || txt.contains("pontevedra") || txt.contains("lugo") || txt.contains("ourense")) return "Galicia";
        if (txt.contains("pais vasco") || txt.contains("euskadi") || txt.contains("bizkaia") || txt.contains("vizcaya") || txt.contains("gipuzkoa") || txt.contains("guipuzcoa") || txt.contains("alava") || txt.contains("araba")) return "País Vasco";
        if (txt.contains("castilla y leon") || txt.contains("valladolid") || txt.contains("salamanca") || txt.contains("burgos") || txt.contains("leon")) return "Castilla y León";
        if (txt.contains("castilla-la mancha") || txt.contains("toledo") || txt.contains("albacete") || txt.contains("ciudad real") || txt.contains("cuenca") || txt.contains("guadalajara")) return "Castilla-La Mancha";
        if (txt.contains("canarias") || txt.contains("tenerife") || txt.contains("las palmas")) return "Canarias";
        if (txt.contains("aragon") || txt.contains("zaragoza") || txt.contains("huesca") || txt.contains("teruel")) return "Aragón";
        if (txt.contains("murcia")) return "Región de Murcia";
        if (txt.contains("extremadura") || txt.contains("badajoz") || txt.contains("caceres")) return "Extremadura";
        if (txt.contains("asturias")) return "Principado de Asturias";
        if (txt.contains("balears") || txt.contains("baleares") || txt.contains("mallorca")) return "Illes Balears";
        if (txt.contains("navarra")) return "Comunidad Foral de Navarra";
        if (txt.contains("cantabria")) return "Cantabria";
        if (txt.contains("la rioja")) return "La Rioja";
        if (txt.contains("ceuta")) return "Ceuta";
        if (txt.contains("melilla")) return "Melilla";
        return "Adm. General / Estatal";
    }

    private static String escaparHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String generarHTML(
            String puestoInput,
            String puestoBuscado,
            String ccaaSeleccionada,
            String fechaInputHtml,
            LocalDate fechaConsulta,
            String horaSync,
            List<OfertaBOE> resultados,
            String mensajeError
    ) {
        String[] comunidades = {
                "TODAS", "Comunidad de Madrid", "Andalucía", "Cataluña",
                "Comunitat Valenciana", "Galicia", "Castilla y León", "País Vasco",
                "Castilla-La Mancha", "Canarias", "Región de Murcia", "Aragón",
                "Extremadura", "Principado de Asturias", "Illes Balears",
                "Comunidad Foral de Navarra", "Cantabria", "La Rioja", "Ceuta", "Melilla"
        };

        StringBuilder opcionesCcaa = new StringBuilder();
        for (String c : comunidades) {
            String label = c.equals("TODAS") ? "TODAS (incluye la Adm. General del Estado)" : c;
            String selected = c.equalsIgnoreCase(ccaaSeleccionada) ? " selected" : "";
            opcionesCcaa.append("<option value=\"").append(escaparHtml(c)).append("\"").append(selected).append(">")
                    .append(escaparHtml(label)).append("</option>");
        }

        StringBuilder filasTabla = new StringBuilder();
        if (mensajeError != null) {
            filasTabla.append("<tr><td colspan='4' class='empty-msg'>")
                    .append(escaparHtml(mensajeError))
                    .append("</td></tr>");
        } else if (resultados.isEmpty()) {
            filasTabla.append("<tr><td colspan='4' class='empty-msg'>")
                    .append("No se han encontrado ofertas para <strong>").append(escaparHtml(puestoBuscado))
                    .append("</strong> en el BOE del <strong>").append(fechaConsulta.format(FORMATO_ES)).append("</strong> (")
                    .append(escaparHtml(ccaaSeleccionada)).append(").<br>")
                    .append("<small>El sumario diario del BOE solo publica títulos generales de convocatorias. ")
                    .append("Prueba a buscar <strong>*</strong> para ver todas las plazas publicadas hoy o elige otra fecha.</small><br>")
                    .append("<a class='btn-ver-todas' href='/?puesto=*&ccaa=TODAS&fecha=").append(escaparHtml(fechaInputHtml))
                    .append("'>Ver todas las convocatorias de este BOE</a>")
                    .append("</td></tr>");
        } else {
            for (OfertaBOE o : resultados) {
                filasTabla.append("<tr>")
                        .append("<td><strong>").append(escaparHtml(o.organismo())).append("</strong></td>")
                        .append("<td>").append(escaparHtml(o.descripcion())).append("</td>")
                        .append("<td><span class='badge'>").append(escaparHtml(o.ambito())).append("</span></td>")
                        .append("<td><a class='btn-pdf' href='").append(escaparHtml(o.urlPdf()))
                        .append("' target='_blank' rel='noopener'>Ver BOE (PDF)</a></td>")
                        .append("</tr>");
            }
        }

        return """
                <!DOCTYPE html>
                <html lang="es">
                <head>
                    <meta charset="UTF-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1.0">
                    <title>Buscador de Empleo Público - BOE Técnico Auxiliar de Informática</title>
                    <style>
                        * { box-sizing: border-box; margin: 0; padding: 0; font-family: 'Segoe UI', system-ui, -apple-system, sans-serif; }
                        body { background-color: #f1f5f9; color: #1e293b; line-height: 1.5; }
                        header { background: linear-gradient(135deg, #1e3a8a, #1d4ed8); color: white; padding: 24px 32px; display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 16px; box-shadow: 0 2px 8px rgba(0,0,0,0.1); }
                        header h1 { font-size: 1.5rem; font-weight: 800; letter-spacing: 0.5px; }
                        header p { font-size: 0.9rem; color: #dbeafe; margin-top: 4px; }
                        .sync-box { background: rgba(255,255,255,0.14); border: 1px solid rgba(255,255,255,0.25); padding: 10px 16px; border-radius: 8px; font-size: 0.85rem; }
                        .sync-dot { color: #4ade80; font-weight: bold; }
                        main { max-width: 1120px; margin: 28px auto; padding: 0 20px; }
                        .card { background: white; border-radius: 12px; padding: 24px 28px; box-shadow: 0 1px 4px rgba(0,0,0,0.06); margin-bottom: 24px; border: 1px solid #e2e8f0; }
                        .card h2 { font-size: 1.15rem; color: #0f172a; margin-bottom: 20px; }
                        .grid-form { display: grid; grid-template-columns: repeat(auto-fit, minmax(260px, 1fr)); gap: 20px; }
                        .field label { display: block; font-weight: 600; font-size: 0.9rem; margin-bottom: 6px; color: #334155; }
                        .field input, .field select { width: 100%; padding: 10px 12px; border: 1px solid #cbd5e1; border-radius: 8px; font-size: 0.95rem; background: #fff; }
                        .field input:focus, .field select:focus { outline: none; border-color: #2563eb; box-shadow: 0 0 0 3px rgba(37,99,235,0.15); }
                        .hint { display: block; font-size: 0.78rem; color: #64748b; margin-top: 6px; }
                        .actions { display: flex; justify-content: center; gap: 12px; margin-top: 24px; }
                        .btn-primary { background: #1e3a8a; color: white; border: none; padding: 11px 24px; border-radius: 8px; font-weight: 600; font-size: 0.95rem; cursor: pointer; transition: background 0.2s; }
                        .btn-primary:hover { background: #1d4ed8; }
                        .btn-secondary { background: #e2e8f0; color: #334155; text-decoration: none; padding: 11px 22px; border-radius: 8px; font-weight: 600; font-size: 0.95rem; display: inline-flex; align-items: center; }
                        .btn-secondary:hover { background: #cbd5e1; }
                        .summary-bar { background: #eff6ff; border-left: 4px solid #1d4ed8; padding: 12px 16px; border-radius: 6px; margin-bottom: 18px; font-size: 0.95rem; color: #1e3a8a; }
                        table { width: 100%; border-collapse: collapse; font-size: 0.92rem; }
                        th { background: #f8fafc; text-align: left; padding: 12px 14px; border-bottom: 2px solid #e2e8f0; color: #334155; font-weight: 700; }
                        td { padding: 14px; border-bottom: 1px solid #e2e8f0; vertical-align: top; }
                        tr:hover td { background: #f8fafc; }
                        .badge { display: inline-block; background: #e0f2fe; color: #0369a1; padding: 4px 10px; border-radius: 999px; font-size: 0.8rem; font-weight: 600; white-space: nowrap; }
                        .btn-pdf { display: inline-block; background: #dc2626; color: white; text-decoration: none; padding: 6px 12px; border-radius: 6px; font-size: 0.82rem; font-weight: 600; white-space: nowrap; }
                        .btn-pdf:hover { background: #b91c1c; }
                        .btn-ver-todas { display: inline-block; margin-top: 12px; background: #1d4ed8; color: white; text-decoration: none; padding: 8px 16px; border-radius: 6px; font-size: 0.88rem; font-weight: 600; }
                        .empty-msg { text-align: center; padding: 36px 20px; color: #64748b; }
                        footer { text-align: center; color: #64748b; font-size: 0.82rem; padding: 20px; }
                    </style>
                </head>
                <body>
                    <header>
                        <div>
                            <h1>BUSCADOR DE EMPLEO PÚBLICO - BOE</h1>
                            <p>Técnico Auxiliar de Informática (Oposiciones y Bolsas de Empleo)</p>
                        </div>
                        <div class="sync-box">
                            <div><span class="sync-dot">●</span> Actualización automática diaria: ACTIVA</div>
                            <div>Última sincronización: <strong>%s</strong></div>
                        </div>
                    </header>

                    <main>
                        <section class="card">
                            <h2>Búsqueda de ofertas de empleo público en el BOE</h2>
                            <form method="get" action="/">
                                <div class="grid-form">
                                    <div class="field">
                                        <label for="puesto">Puesto deseado (opcional):</label>
                                        <input type="text" id="puesto" name="puesto" value="%s" placeholder="Ej: Informática, Administrativo, * para todo">
                                        <span class="hint">Si se deja en blanco, buscará <strong>Técnico Auxiliar de Informática</strong> (escribe <strong>*</strong> para ver todas)</span>
                                    </div>
                                    <div class="field">
                                        <label for="ccaa">Comunidad Autónoma:</label>
                                        <select id="ccaa" name="ccaa">%s</select>
                                    </div>
                                    <div class="field">
                                        <label for="fecha">Fecha elegida (opcional):</label>
                                        <input type="date" id="fecha" name="fecha" value="%s">
                                        <span class="hint">Si se deja en blanco, buscará en el último BOE publicado (%s)</span>
                                    </div>
                                </div>
                                <div class="actions">
                                    <button type="submit" class="btn-primary">🔍 Buscar Ofertas</button>
                                    <a href="/" class="btn-secondary">Limpiar</a>
                                </div>
                            </form>
                        </section>

                        <section class="card">
                            <h2>Resultados de la Búsqueda</h2>
                            <div class="summary-bar">
                                Se han encontrado <strong>%d oferta(s)</strong> de <strong>%s</strong> en el BOE del <strong>%s</strong>
                            </div>
                            <div style="overflow-x:auto;">
                                <table>
                                    <thead>
                                        <tr>
                                            <th>Organismo / Administración</th>
                                            <th>Descripción de la Convocatoria</th>
                                            <th>Ámbito</th>
                                            <th>Enlace BOE</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        %s
                                    </tbody>
                                </table>
                            </div>
                        </section>
                    </main>

                    <footer>
                        Proyecto Técnico Auxiliar de Informática - IES Ignacio Ellacuría | Actualización automática vía API Oficial del BOE
                    </footer>
                </body>
                </html>
                """.formatted(
                escaparHtml(horaSync),
                escaparHtml(puestoInput),
                opcionesCcaa.toString(),
                escaparHtml(fechaInputHtml),
                escaparHtml(fechaConsulta.format(FORMATO_ES)),
                resultados.size(),
                escaparHtml(puestoBuscado),
                escaparHtml(fechaConsulta.format(FORMATO_ES)),
                filasTabla.toString()
        );
    }
}
