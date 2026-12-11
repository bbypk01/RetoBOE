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
        PALABRAS_CCAA.put("Galicia", List.of("galicia", "coruna", "pontevedra", "lugo", "ourense", "
