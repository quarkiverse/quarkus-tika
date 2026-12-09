package io.quarkus.tika.runtime;

import java.util.Map;
import java.util.Optional;

import io.quarkus.runtime.annotations.ConfigPhase;
import io.quarkus.runtime.annotations.ConfigRoot;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

/**
 * Tika parser configuration
 */
@ConfigMapping(prefix = "quarkus.tika")
@ConfigRoot(phase = ConfigPhase.BUILD_AND_RUN_TIME_FIXED)
public interface TikaConfiguration {
    /**
     * The resource path within the application artifact to the Tika JSON configuration file,
     * for example {@code tika-config.json}.
     * <p>
     * Apache Tika 4 no longer supports the XML configuration: a {@code tika-config.xml} file must be
     * converted to JSON.
     */
    Optional<String> tikaConfigPath();

    /**
     * Comma separated list of the parsers which must be supported.
     * <p>
     * Most of the document formats recognized by Apache Tika are supported by default but it affects
     * the application memory and native executable sizes. One can list only the required parsers in
     * {@code tika-config.json} to minimize a number of parsers loaded into the memory, but using this
     * property is recommended to achieve both optimizations.
     * <p>
     * Either the abbreviated or full parser class names can be used.
     * Only PDF and OpenDocument format parsers can be listed using the reserved 'pdf' and 'odf' abbreviations.
     * Custom class name abbreviations have to be used for all other parsers.
     * For example:
     *
     * <pre>
     * // Only PDF parser is required:
     * quarkus.tika.parsers = pdf
     * // Only PDF and OpenDocument parsers are required:
     * quarkus.tika.parsers = pdf,odf
     * </pre>
     *
     * This property will have no effect if the `tikaConfigPath' property has been set.
     */
    Optional<String> parsers();

    /**
     * Configuration of the individual parsers.
     * For example:
     *
     * <pre>
     * quarkus.tika.parsers = pdf,odf
     * quarkus.tika.parser-options.pdf.sort-by-position = true
     */
    Map<String, Map<String, String>> parserOptions();

    /**
     * Full parser class name for a given parser abbreviation.
     * For example:
     *
     * <pre>
     * quarkus.tika.parsers = classparser
     * quarkus.tika.parser.classparser = org.apache.tika.parser.asm.ClassParser
     */
    Map<String, String> parser();

    /**
     * Controls how the content of the embedded documents is parsed.
     * By default it is appended to the main document content.
     * Setting this property to false makes the content of each of the embedded documents
     * available separately.
     */
    @WithDefault("true")
    boolean appendEmbeddedContent();
}
