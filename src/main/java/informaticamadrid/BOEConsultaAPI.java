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
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class BOEConsultaAPI {

    private static final String API_BASE_URL = "https://boe.es/datosabiertos/api/boe/sumario/";
    private static final String NOMBRE_SECCION_OPOSICIONES = "II. Autoridades y personal. - B. Oposiciones y concursos";
    private static final DateTimeFormatter FORMATO_API = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter FORMATO_VISUAL = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final ZoneId ZONA_MADRID = ZoneId.of("Europe/Madrid");

    // Caché para actualización automática diaria
    private static List<OfertaBOE> cacheOfertasHoy = new ArrayList<>();
    private static String fechaUltimoBoeDisponible = "";
    private static String ultimaSincronizacion = "Pendiente";

    // Mapa de Comunidades Autónomas y sus provincias/palabras clave para filtrar
    private static final Map<String, List<String>> PALABRAS_CCAA = new LinkedHashMap<>();
    static {
        PALABRAS_CCAA.put("TODAS", Collections.emptyList());
        PALABRAS_CCAA.put("Comunidad de Madrid", List.of("madrid", "alcorcon", "mostoles", "getafe", "leganes", "alcala de henares", "fuenlabrada", "parla", "torrejon", "alcobendas", "las rozas", "pozuelo"));
        PALABRAS_CCAA.put("Andalucía", List.of("andalucia", "sevilla", "malaga", "cadiz", "granada", "cordoba", "almeria", "huelva", "jaen", "jerez", "marbella"));
        PALABRAS_CCAA.put("Aragón", List.of("aragon", "zaragoza", "huesca", "teruel"));
        PALABRAS_CCAA.put("Asturias", List.of("asturias", "oviedo", "gijon", "aviles"));
        PALABRAS_CCAA.put("Islas Baleares", List.of("baleares", "illes balears", "palma", "mallorca", "menorca", "ibiza", "eivissa"));
        PALABRAS_CCAA.put("Canarias", List.of("canarias", "las palmas", "tenerife", "lanzarote", "fuerteventura"));
        PALABRAS_CCAA.put("Cantabria", List.of("cantabria", "santander", "torrelavega"));
        PALABRAS_CCAA.put("Castilla-La Mancha", List.of("castilla-la mancha", "toledo", "albacete", "ciudad real", "cuenca", "guadalajara", "talavera"));
        PALABRAS_CCAA.put("Castilla y León", List.of("castilla y leon", "valladolid", "burgos", "salamanca", "leon", "palencia", "zamora", "avila", "segovia", "soria"));
        PALABRAS_CCAA.put("Cataluña", List.of("cataluna", "catalunya", "barcelona", "girona", "lleida", "tarragona", "hospitalet", "badalona", "terrassa", "sabadell"));
        PALABRAS_CCAA.put("Comunidad Valenciana", List.of("valencia", "alicante", "castellon", "generalitat valenciana", "elche", "elx"));
        PALABRAS_CCAA.put("Extremadura", List.of("extremadura", "badajoz", "caceres", "merida"));
        PALABRAS_CCAA.put("Galicia", List.of("galicia", "coruna", "pontevedra", "lugo", "ourense", "vigo", "santiago de compostela"));
        PALABRAS_CCAA.put("Región de Murcia", List.of("murcia", "cartagena", "lorca"));
        PALABRAS_CCAA.put("Comunidad Foral de Navarra", List.of("navarra", "pamplona", "iruna"));
        PALABRAS_CCAA.put("País Vasco", List.of("pais vasco", "euskadi", "vizcaya", "bizkaia", "guipuzcoa", "gipuzkoa", "alava", "araba", "bilbao", "donostia", "san sebastian", "vitoria", "gasteiz"));
        PALABRAS_CCAA.put("La Rioja", List.of("la rioja", "logrono"));
        PALABRAS_CCAA.put("Ciudades Autónomas", List.of("ceuta", "melilla"));
    }

    public static class OfertaBOE {
        public String organismo;
        public String titulo;
        public String identificador;
        public String urlPdf;
        public String urlHtml;
        public String fecha;

        public OfertaBOE(String organismo, String titulo, String identificador, String urlPdf, String urlHtml, String fecha) {
            this.organismo = organismo;
            this.titulo = titulo;
            this.identificador = identificador;
            this.urlPdf = urlPdf;
            this.urlHtml = urlHtml;
            this.fecha = fecha;
        }
    }

    public static void main(String[] args) {
        // 1. Primera carga automática al arrancar
        actualizarCacheDiaria();

        // 2. Tarea programada que actualiza los datos automáticamente cada 6 horas (y cada día nuevo)
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
        scheduler.scheduleAtFixedRate(BOEConsultaAPI::actualizarCacheDiaria, 6, 6, TimeUnit.HOURS);

        // 3. Arrancar servidor web (usa variable PORT de Render o 8080 en local)
        int puerto = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        Javalin app = Javalin.create().start(puerto);

        app.get("/", ctx -> {
            // Si cambió el día desde la última sincronización, refrescar automáticamente
            String hoyStr = LocalDate.now(ZONA_MADRID).format(FORMATO_VISUAL);
            if (!ultimaSincronizacion.startsWith(hoyStr)) {
                actualizarCacheDiaria();
            }

            String puestoParam = ctx.queryParam("puesto");
            String ccaaParam = ctx.queryParam("ccaa");
            String fechaParam = ctx.queryParam("fecha");
            boolean limpiar = ctx.queryParam("limpiar") != null;

            if (limpiar) {
                puestoParam = "";
                ccaaParam = "TODAS";
                fechaParam = "";
            }

            String puestoBusqueda = (puestoParam == null || puestoParam.isBlank())
                    ? "Técnico Auxiliar de Informática"
                    : puestoParam.trim();
            String ccaaSeleccionada = (ccaaParam == null || !PALABRAS_CCAA.containsKey(ccaaParam))
                    ? "TODAS"
                    : ccaaParam;

            List<OfertaBOE> todasOfertasFecha;
            String fechaMostrada;

            if (fechaParam != null && !fechaParam.isBlank()) {
                // El input HTML date devuelve yyyy-MM-dd -> lo pasamos a yyyyMMdd
                LocalDate fechaElegida = LocalDate.parse(fechaParam);
                String fechaApi = fechaElegida.format(FORMATO_API);
                fechaMostrada = fechaElegida.format(FORMATO_VISUAL);
                todasOfertasFecha = consultarBoePorFecha(fechaApi, fechaMostrada);
            } else {
                // Si se deja en blanco, usa automáticamente el último BOE publicado
                todasOfertasFecha = cacheOfertasHoy;
                fechaMostrada = fechaUltimoBoeDisponible;
            }

            List<OfertaBOE> resultadosFiltrados = filtrarOfertas(todasOfertasFecha, puestoBusqueda, ccaaSeleccionada);

            ctx.html(generarHtml(
                    puestoParam == null ? "" : puestoParam,
                    puestoBusqueda,
                    ccaaSeleccionada,
                    fechaParam == null ? "" : fechaParam,
                    fechaMostrada,
                    resultadosFiltrados
            ));
        });
    }

    private static synchronized void actualizarCacheDiaria() {
        LocalDate fecha = LocalDate.now(ZONA_MADRID);
        // Si hoy es domingo o aún no salió el BOE (antes de las 07:30), retrocede hasta 4 días para hallar el último BOE
        for (int i = 0; i < 5; i++) {
            LocalDate intento = fecha.minusDays(i);
            String fechaApi = intento.format(FORMATO_API);
            String fechaVis = intento.format(FORMATO_VISUAL);
            List<OfertaBOE> ofertas = consultarBoePorFecha(fechaApi, fechaVis);
            if (!ofertas.isEmpty()) {
                cacheOfertasHoy = ofertas;
                fechaUltimoBoeDisponible = fechaVis;
                ultimaSincronizacion = LocalDateTime.now(ZONA_MADRID).format(DateTimeFormatter.ofPattern("dd/MM/yyyy - HH:mm")) + " h";
                System.out.println("✅ Cache actualizada con BOE del " + fechaVis + " (" + ofertas.size() + " anuncios totales en sección Oposiciones)");
                return;
            }
        }
    }

    private static List<OfertaBOE> consultarBoePorFecha(String fechaApi, String fechaVisual) {
        List<OfertaBOE> lista = new ArrayList<>();
        try {
            HttpClient cliente = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();
            HttpRequest peticion = HttpRequest.newBuilder()
                    .uri(URI.create(API_BASE_URL + fechaApi))
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            HttpResponse<String> respuesta = cliente.send(peticion, HttpResponse.BodyHandlers.ofString());

            if (respuesta.statusCode() == 200) {
                ObjectMapper mapper = new ObjectMapper();
                JsonNode rootNode = mapper.readTree(respuesta.body());
                JsonNode diarioNode = rootNode.path("data").path("sumario").path("diario");

                if (diarioNode.isArray() && !diarioNode.isEmpty()) {
                    JsonNode seccionesNode = diarioNode.get(0).path("seccion");
                    for (JsonNode seccion : getNodes(seccionesNode)) {
                        if (NOMBRE_SECCION_OPOSICIONES.equals(seccion.path("nombre").asText())) {
                            for (JsonNode departamento : getNodes(seccion.path("departamento"))) {
                                String nombreDepartamento = departamento.path("nombre").asText();
                                for (JsonNode epigrafe : getNodes(departamento.path("epigrafe"))) {
                                    for (JsonNode item : getNodes(epigrafe.path("item"))) {
                                        String titulo = item.path("titulo").asText("");
                                        String id = item.path("identificador").asText("");
                                        String urlPdf = item.path("url_pdf").path("texto").asText("");
                                        String urlHtml = item.path("url_html").asText("");
                                        if (!titulo.isEmpty()) {
                                            lista.add(new OfertaBOE(nombreDepartamento, titulo, id, urlPdf, urlHtml, fechaVisual));
                                        }
                                    }
                                }
                            }
                            break;
                        }
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("Error consultando BOE (" + fechaApi + "): " + e.getMessage());
        }
        return lista;
    }

    private static List<OfertaBOE> filtrarOfertas(List<OfertaBOE> ofertas, String puesto, String ccaa) {
        List<OfertaBOE> filtradas = new ArrayList<>();
        String puestoNorm = normalizar(puesto);
        // Permitir coincidencia flexible para Técnico/a Auxiliar de Informática
        boolean esBusquedaDefaultTAI = puestoNorm.contains("tecnico auxiliar de informatica") || puestoNorm.contains("tecnico/a auxiliar de informatica");

        List<String> keywordsCcaa = PALABRAS_CCAA.getOrDefault(ccaa, Collections.emptyList());

        for (OfertaBOE o : ofertas) {
            String tituloNorm = normalizar(o.titulo);
            String orgNorm = normalizar(o.organismo);

            // 1. Filtro por puesto
            boolean coincidePuesto;
            if (esBusquedaDefaultTAI) {
                coincidePuesto = tituloNorm.contains("tecnico auxiliar de informatica")
                        || tituloNorm.contains("tecnica auxiliar de informatica")
                        || tituloNorm.contains("tecnico/a auxiliar de informatica")
                        || (tituloNorm.contains("auxiliar") && tituloNorm.contains("informatica"));
            } else {
                coincidePuesto = tituloNorm.contains(puestoNorm);
            }

            if (!coincidePuesto) continue;

            // 2. Filtro por Comunidad Autónoma
            boolean coincideCcaa = false;
            if ("TODAS".equals(ccaa)) {
                coincideCcaa = true;
            } else {
                for (String kw : keywordsCcaa) {
                    if (tituloNorm.contains(kw) || orgNorm.contains(kw)) {
                        coincideCcaa = true;
                        break;
                    }
                }
            }

            if (coincideCcaa) {
                filtradas.add(o);
            }
        }
        return filtradas;
    }

    private static String normalizar(String texto) {
        if (texto == null) return "";
        String sinAcentos = Normalizer.normalize(texto, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
        return sinAcentos.toLowerCase(Locale.ROOT).trim();
    }

    private static Iterable<JsonNode> getNodes(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return Collections.emptyList();
        if (node.isArray()) return node;
        if (node.isObject()) return Collections.singletonList(node);
        return Collections.emptyList();
    }

    private static String generarHtml(String puestoInput, String puestoUsado, String ccaaSeleccionada, String fechaInput, String fechaMostrada, List<OfertaBOE> resultados) {
        StringBuilder opcionesCcaa = new StringBuilder();
        for (String ccaa : PALABRAS_CCAA.keySet()) {
            String etiqueta = "TODAS".equals(ccaa) ? "TODAS (incluye la Adm. General del Estado)" : ccaa;
            String selected = ccaa.equals(ccaaSeleccionada) ? "selected" : "";
            opcionesCcaa.append("<option value=\"").append(ccaa).append("\" ").append(selected).append(">")
                        .append(etiqueta).append("</option>\n");
        }

        StringBuilder filasTabla = new StringBuilder();
        if (resultados.isEmpty()) {
            filasTabla.append("""
                <tr>
                    <td colspan="4" style="text-align:center; padding: 24px; color: #64748b;">
                        No se han encontrado ofertas para <strong>%s</strong> en el BOE del <strong>%s</strong> (%s).<br>
                        <small>Prueba a seleccionar "TODAS" en Comunidad Autónoma o elige otra fecha laborable en el calendario.</small>
                    </td>
                </tr>
            """.formatted(escaparHtml(puestoUsado), fechaMostrada, escaparHtml(ccaaSeleccionada)));
        } else {
            for (OfertaBOE o : resultados) {
                String enlaceFinal = !o.urlPdf.isEmpty() ? o.urlPdf : o.urlHtml;
                filasTabla.append("""
                    <tr>
                        <td><strong>%s</strong></td>
                        <td>%s</td>
                        <td><span class="badge">%s</span></td>
                        <td><a href="%s" target="_blank" class="btn-link">%s (Ver PDF)</a></td>
                    </tr>
                """.formatted(
                        escaparHtml(o.organismo),
                        escaparHtml(o.titulo),
                        o.organismo.contains("LOCAL") ? "Adm. Local / Ayto." : "Estado / Autonómica",
                        enlaceFinal,
                        escaparHtml(o.identificador)
                ));
            }
        }

        return """
        <!DOCTYPE html>
        <html lang="es">
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <title>Buscador de Empleo Público - BOE | Técnico Auxiliar de Informática</title>
            <style>
                * { box-sizing: border-box; font-family: 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; }
                body { margin: 0; background-color: #f1f5f9; color: #1e293b; }
                header { background: linear-gradient(135deg, #1e3a8a, #1d4ed8); color: white; padding: 22px 40px; display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 15px; }
                header h1 { margin: 0; font-size: 1.5rem; letter-spacing: 0.5px; }
                header p { margin: 4px 0 0; font-size: 0.9rem; color: #dbeafe; }
                .status-box { background: rgba(255,255,255,0.15); border: 1px solid rgba(255,255,255,0.3); padding: 10px 16px; border-radius: 8px; font-size: 0.85rem; }
                .status-box strong { color: #86efac; display: block; }
                .container { max-width: 1150px; margin: 28px auto; padding: 0 20px; }
                .card { background: white; border-radius: 10px; box-shadow: 0 2px 10px rgba(0,0,0,0.06); padding: 24px; margin-bottom: 24px; }
                .card h2 { margin-top: 0; font-size: 1.15rem; color: #0f172a; border-bottom: 1px solid #e2e8f0; padding-bottom: 12px; }
                .form-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(260px, 1fr)); gap: 20px; margin-top: 16px; }
                label { display: block; font-weight: 600; font-size: 0.9rem; margin-bottom: 6px; }
                input, select { width: 100%%; padding: 10px 12px; border: 1px solid #cbd5e1; border-radius: 6px; font-size: 0.95rem; }
                .help-text { font-size: 0.78rem; color: #64748b; margin-top: 5px; }
                .actions { margin-top: 22px; display: flex; gap: 12px; justify-content: center; }
                .btn { padding: 10px 22px; border-radius: 6px; font-weight: 600; cursor: pointer; border: none; font-size: 0.95rem; text-decoration: none; }
                .btn-primary { background-color: #1e3a8a; color: white; }
                .btn-primary:hover { background-color: #1d4ed8; }
                .btn-secondary { background-color: #e2e8f0; color: #334155; }
                .btn-secondary:hover { background-color: #cbd5e1; }
                .summary-bar { background: #f8fafc; border-left: 4px solid #1d4ed8; padding: 12px 16px; margin-bottom: 16px; font-size: 0.95rem; }
                table { width: 100%%; border-collapse: collapse; font-size: 0.9rem; }
                th { background-color: #f8fafc; text-align: left; padding: 12px; border-bottom: 2px solid #e2e8f0; color: #475569; }
                td { padding: 12px; border-bottom: 1px solid #e2e8f0; vertical-align: top; }
                tr:hover { background-color: #f8fafc; }
                .badge { background: #e0e7ff; color: #1e40af; padding: 4px 8px; border-radius: 4px; font-size: 0.8rem; font-weight: 600; white-space: nowrap; }
                .btn-link { color: #1d4ed8; font-weight: 600; text-decoration: none; white-space: nowrap; }
                .btn-link:hover { text-decoration: underline; }
                footer { text-align: center; padding: 20px; color: #64748b; font-size: 0.82rem; }
            </style>
        </head>
        <body>
            <header>
                <div>
                    <h1>BUSCADOR DE EMPLEO PÚBLICO - BOE</h1>
                    <p>Técnico Auxiliar de Informática (Oposiciones y Bolsas de Empleo)</p>
                </div>
                <div class="status-box">
                    <strong>● Actualización automática diaria: ACTIVA</strong>
                    Última sincronización: %s
                </div>
            </header>

            <div class="container">
                <div class="card">
                    <h2>Búsqueda de ofertas de empleo público en el BOE</h2>
                    <form method="GET" action="/">
                        <div class="form-grid">
                            <div>
                                <label for="puesto">Puesto deseado (opcional):</label>
                                <input type="text" id="puesto" name="puesto" value="%s" placeholder="Técnico/a Auxiliar de Informática (por defecto)">
                                <div class="help-text">Si se deja en blanco, buscará <strong>Técnico Auxiliar de Informática</strong></div>
                            </div>
                            <div>
                                <label for="ccaa">Comunidad Autónoma:</label>
                                <select id="ccaa" name="ccaa">
                                    %s
                                </select>
                            </div>
                            <div>
                                <label for="fecha">Fecha elegida (opcional):</label>
                                <input type="date" id="fecha" name="fecha" value="%s">
                                <div class="help-text">Si se deja en blanco, buscará en el <strong>último BOE publicado (%s)</strong></div>
                            </div>
                        </div>
                        <div class="actions">
                            <button type="submit" class="btn btn-primary">🔍 Buscar Ofertas</button>
                            <a href="/?limpiar=1" class="btn btn-secondary">Limpiar</a>
                        </div>
                    </form>
                </div>

                <div class="card">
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
                </div>
            </div>

            <footer>
                Proyecto Técnico Auxiliar de Informática - IES Ignacio Ellacuría | Actualización automática vía API Oficial del BOE
            </footer>
        </body>
        </html>
        """.formatted(
                ultimaSincronizacion,
                escaparHtml(puestoInput),
                opcionesCcaa.toString(),
                escaparHtml(fechaInput),
                fechaUltimoBoeDisponible,
                resultados.size(),
                escaparHtml(puestoUsado),
                fechaMostrada,
                filasTabla.toString()
        );
    }

    private static String escaparHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}