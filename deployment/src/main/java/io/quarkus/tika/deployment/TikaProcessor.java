package io.quarkus.tika.deployment;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.tika.config.JsonConfig;
import org.apache.tika.config.loader.ComponentRegistry;
import org.apache.tika.config.loader.TikaJsonConfig;
import org.apache.tika.config.loader.TikaLoader;
import org.apache.tika.detect.Detector;
import org.apache.tika.detect.EncodingDetector;
import org.apache.tika.parser.Parser;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.quarkus.arc.deployment.AdditionalBeanBuildItem;
import io.quarkus.arc.deployment.BeanContainerBuildItem;
import io.quarkus.deployment.annotations.BuildProducer;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.annotations.ExecutionTime;
import io.quarkus.deployment.annotations.Record;
import io.quarkus.deployment.builditem.FeatureBuildItem;
import io.quarkus.deployment.builditem.NativeImageEnableAllCharsetsBuildItem;
import io.quarkus.deployment.builditem.nativeimage.NativeImageResourceBuildItem;
import io.quarkus.deployment.builditem.nativeimage.NativeImageResourcePatternsBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ReflectiveClassBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ServiceProviderBuildItem;
import io.quarkus.deployment.util.ServiceUtil;
import io.quarkus.tika.TikaParseException;
import io.quarkus.tika.runtime.TikaConfiguration;
import io.quarkus.tika.runtime.TikaParserProducer;
import io.quarkus.tika.runtime.TikaRecorder;

public class TikaProcessor {

    private static final String FEATURE = "tika";

    private static final Set<String> NOT_NATIVE_READY_PARSERS = Set.of(
            "org.apache.tika.parser.mat.MatParser",
            "org.apache.tika.parser.journal.GrobidRESTParser",
            "org.apache.tika.parser.journal.JournalParser",
            "org.apache.tika.parser.jdbc.SQLite3Parser",
            "org.apache.tika.parser.mail.RFC822Parser",
            "org.apache.tika.parser.pkg.CompressorParser",
            "org.apache.tika.parser.geo.topic.GeoParser");

    /**
     * The marker which makes Tika load all the parsers available via SPI, see
     * {@link #generateTikaJsonConfiguration(Map, boolean)}
     */
    private static final String DEFAULT_PARSER = "default-parser";

    private static final Pattern NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Map<String, String> PARSER_ABBREVIATIONS = Map.of(
            "pdf", "org.apache.tika.parser.pdf.PDFParser",
            "odf", "org.apache.tika.parser.odf.OpenDocumentParser");

    @BuildStep
    FeatureBuildItem feature() {
        return new FeatureBuildItem(FEATURE);
    }

    @BuildStep
    AdditionalBeanBuildItem beans() {
        return AdditionalBeanBuildItem.unremovableOf(TikaParserProducer.class);
    }

    /**
     * Prevents the java.io.UnsupportedEncodingException: windows-1252 error in native mode
     */
    @BuildStep
    NativeImageEnableAllCharsetsBuildItem enableAllCharsets() {
        return new NativeImageEnableAllCharsetsBuildItem();
    }

    @BuildStep
    public void registerTikaCoreResources(BuildProducer<NativeImageResourceBuildItem> resource) {
        resource.produce(new NativeImageResourceBuildItem("org/apache/tika/mime/tika-mimetypes.xml"));
        resource.produce(new NativeImageResourceBuildItem("org/apache/tika/parser/external/tika-external-parsers.xml"));
    }

    /**
     * Tika 4 resolves the component names used in the JSON configuration with the
     * META-INF/tika/*.idx files of every module
     */
    @BuildStep
    NativeImageResourcePatternsBuildItem registerTikaComponentIndexes() {
        return NativeImageResourcePatternsBuildItem.builder().includeGlob("META-INF/tika/*.idx").build();
    }

    @BuildStep
    public void registerTikaParsersResources(BuildProducer<NativeImageResourceBuildItem> resource) {
        resource.produce(new NativeImageResourceBuildItem("org/apache/tika/parser/pdf/PDFParser.properties"));
    }

    @BuildStep
    @Record(ExecutionTime.STATIC_INIT)
    void initializeTikaParser(BeanContainerBuildItem beanContainer, TikaRecorder recorder,
            BuildProducer<ServiceProviderBuildItem> serviceProvider,
            BuildProducer<ReflectiveClassBuildItem> reflectiveClass, TikaConfiguration configuration)
            throws Exception {
        Map<String, List<TikaParserParameter>> parsers = getSupportedParserConfig(configuration.tikaConfigPath(),
                configuration.parsers(),
                configuration.parserOptions(), configuration.parser());
        boolean allParsers = configuration.tikaConfigPath().isPresent() || configuration.parsers().isEmpty();
        String tikaJsonConfiguration = generateTikaJsonConfiguration(parsers, allParsers);
        if (!allParsers) {
            // Fail the build rather than the application start if the parsers or their options are invalid
            validateTikaJsonConfiguration(tikaJsonConfiguration);
        }
        serviceProvider.produce(new ServiceProviderBuildItem(Parser.class.getName(), parsers.keySet()));
        registerParserConfigForReflection(parsers, reflectiveClass);
        serviceProvider
                .produce(new ServiceProviderBuildItem(Detector.class.getName(), getProviderNames(Detector.class.getName())));
        serviceProvider.produce(new ServiceProviderBuildItem(EncodingDetector.class.getName(),
                getProviderNames(EncodingDetector.class.getName())));

        recorder.initTikaParser(beanContainer.getValue(), configuration, tikaJsonConfiguration);
    }

    private static Set<String> getProviderNames(String serviceProviderName) throws Exception {
        return ServiceUtil.classNamesNamedIn(TikaProcessor.class.getClassLoader(),
                "META-INF/services/" + serviceProviderName);
    }

    public static Map<String, List<TikaParserParameter>> getSupportedParserConfig(Optional<String> tikaConfigPath,
            Optional<String> requiredParsers,
            Map<String, Map<String, String>> parserParamMaps,
            Map<String, String> parserAbbreviations) throws Exception {
        Predicate<String> pred = p -> !NOT_NATIVE_READY_PARSERS.contains(p);
        Set<String> providerNames = getProviderNames(Parser.class.getName());
        if (tikaConfigPath.isPresent() || requiredParsers.isEmpty()) {
            return providerNames.stream().filter(pred).collect(Collectors.toMap(Function.identity(),
                    p -> Collections.emptyList()));
        } else {
            List<String> abbreviations = Arrays.stream(requiredParsers.get().split(",")).map(String::trim)
                    .toList();
            Map<String, String> fullNamesAndAbbreviations = abbreviations.stream()
                    .collect(Collectors.toMap(p -> getParserNameFromConfig(p, parserAbbreviations), Function.identity()));
            return providerNames.stream().filter(pred).filter(fullNamesAndAbbreviations::containsKey)
                    .collect(Collectors.toMap(Function.identity(),
                            p -> getParserConfig(p, parserParamMaps.get(fullNamesAndAbbreviations.get(p)))));
        }
    }

    /**
     * Generates the Tika 4 JSON configuration, for example:
     *
     * <pre>
     * {"parsers":[{"pdf-parser":{"sortByPosition":true}}]}
     * </pre>
     *
     * Tika 4 only accepts the component names registered in the META-INF/tika/parsers.idx files,
     * not the parser class names.
     *
     * If all the parsers are supported then the {@code default-parser} marker is used instead to load
     * them via SPI, excluding the parsers which are not native ready.
     */
    public static String generateTikaJsonConfiguration(Map<String, List<TikaParserParameter>> parserConfig,
            boolean allParsers) throws Exception {
        Map<String, String> componentNames = getParserComponentNames();
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode parsersNode = root.putArray("parsers");
        if (allParsers) {
            Set<String> excluded = new TreeSet<>(getProviderNames(Parser.class.getName()));
            excluded.removeAll(parserConfig.keySet());
            ObjectNode defaultParser = parsersNode.addObject().putObject(DEFAULT_PARSER);
            ArrayNode exclude = defaultParser.putArray("exclude");
            excluded.stream().map(p -> getParserComponentName(p, componentNames)).forEach(exclude::add);
        } else {
            for (Entry<String, List<TikaParserParameter>> parserEntry : parserConfig.entrySet()) {
                ObjectNode parserNode = parsersNode.addObject()
                        .putObject(getParserComponentName(parserEntry.getKey(), componentNames));
                for (TikaParserParameter param : parserEntry.getValue()) {
                    putParameter(parserNode, param);
                }
            }
        }
        return MAPPER.writeValueAsString(root);
    }

    // Parser class name to the component name, for example org.apache.tika.parser.pdf.PDFParser to pdf-parser
    private static Map<String, String> getParserComponentNames() throws Exception {
        ComponentRegistry registry = new ComponentRegistry("parsers", TikaProcessor.class.getClassLoader());
        return registry.getAllComponents().entrySet().stream()
                .collect(Collectors.toMap(e -> e.getValue().componentClass().getName(), Entry::getKey, (a, b) -> a));
    }

    private static String getParserComponentName(String parserClassName, Map<String, String> componentNames) {
        String name = componentNames.get(parserClassName);
        if (name == null) {
            throw new TikaParseException("Parser " + parserClassName
                    + " has no component name registered in META-INF/tika/parsers.idx");
        }
        return name;
    }

    // The configuration values are strings, Tika's strict ObjectMapper needs the JSON types
    private static void putParameter(ObjectNode parserNode, TikaParserParameter param) {
        String value = param.getValue().trim();
        if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
            parserNode.put(param.getName(), Boolean.parseBoolean(value));
        } else if (NUMBER.matcher(value).matches()) {
            parserNode.set(param.getName(), parserNode.numberNode(new BigDecimal(value)));
        } else {
            parserNode.put(param.getName(), param.getValue());
        }
    }

    /**
     * Loads the configured parsers to report the unknown parsers and options at build time.
     */
    public static void validateTikaJsonConfiguration(String tikaJsonConfiguration) {
        try {
            TikaJsonConfig json = TikaJsonConfig.load(
                    new ByteArrayInputStream(tikaJsonConfiguration.getBytes(StandardCharsets.UTF_8)));
            TikaLoader.load(json, TikaProcessor.class.getClassLoader()).loadParsers();
        } catch (Exception e) {
            Throwable cause = e;
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            throw new TikaParseException("Invalid Tika parser configuration " + tikaJsonConfiguration + ": "
                    + (cause == e ? e.getMessage() : e.getMessage() + ": " + cause.getMessage()), e);
        }
    }

    /**
     * Tika 4 parsers are configured with Jackson, either directly or with a config class
     * accepted by one of their constructors, for example {@code PDFParser(PDFParserConfig)}.
     */
    private static void registerParserConfigForReflection(Map<String, List<TikaParserParameter>> parserConfig,
            BuildProducer<ReflectiveClassBuildItem> reflectiveClass) {
        List<String> classNames = new ArrayList<>();
        for (Entry<String, List<TikaParserParameter>> parserEntry : parserConfig.entrySet()) {
            if (parserEntry.getValue().isEmpty()) {
                continue;
            }
            Class<?> parserClass = loadParserClass(parserEntry.getKey());
            classNames.add(parserClass.getName());
            for (Constructor<?> constructor : parserClass.getConstructors()) {
                if (constructor.getParameterCount() == 1) {
                    Class<?> paramType = constructor.getParameterTypes()[0];
                    if (paramType != JsonConfig.class && paramType.getName().startsWith("org.apache.tika.")) {
                        classNames.add(paramType.getName());
                    }
                }
            }
        }
        if (!classNames.isEmpty()) {
            reflectiveClass.produce(ReflectiveClassBuildItem.builder(classNames.toArray(new String[0]))
                    .constructors().methods().fields().build());
        }
    }

    private static List<TikaParserParameter> getParserConfig(String parserName, Map<String, String> parserParamMap) {
        List<TikaParserParameter> parserParams = new LinkedList<>();
        if (parserParamMap != null) {
            for (Map.Entry<String, String> entry : parserParamMap.entrySet()) {
                parserParams.add(new TikaParserParameter(camelCase(entry.getKey()), entry.getValue()));
            }
        }
        return parserParams;
    }

    private static String getParserNameFromConfig(String abbreviation, Map<String, String> parserAbbreviations) {
        if (PARSER_ABBREVIATIONS.containsKey(abbreviation)) {
            return PARSER_ABBREVIATIONS.get(abbreviation);
        }

        if (parserAbbreviations.containsKey(abbreviation)) {
            return parserAbbreviations.get(abbreviation);
        }

        throw new IllegalStateException("The custom abbreviation `" + abbreviation
                + "` can not be resolved to a parser class name, please set a "
                + "quarkus.tika.parser-name." + abbreviation + " property");
    }

    // Convert a property name such as "sort-by-position" to "sortByPosition"
    public static String camelCase(String paramName) {
        StringBuilder sb = new StringBuilder();
        String[] words = paramName.split("-");
        for (int i = 0; i < words.length; i++) {
            sb.append(i > 0 ? capitalize(words[i]) : words[i]);
        }
        return sb.toString();
    }

    private static String capitalize(String paramName) {
        if (paramName == null || paramName.isEmpty()) {
            return paramName;
        }
        char[] chars = paramName.toCharArray();
        chars[0] = Character.toUpperCase(chars[0]);
        return new String(chars);
    }

    private static Class<?> loadParserClass(String parserName) {
        try {
            return TikaProcessor.class.getClassLoader().loadClass(parserName);
        } catch (Throwable t) {
            final String errorMessage = "Parser " + parserName + " can not be loaded";
            throw new TikaParseException(errorMessage);
        }
    }

    public static class TikaParserParameter {
        private final String name;
        private final String value;

        public TikaParserParameter(String name, String value) {
            this.name = name;
            this.value = value;
        }

        public String getName() {
            return name;
        }

        public String getValue() {
            return value;
        }
    }
}