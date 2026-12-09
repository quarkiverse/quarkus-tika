package io.quarkus.tika.runtime;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import org.apache.tika.config.loader.TikaJsonConfig;
import org.apache.tika.config.loader.TikaLoader;
import org.apache.tika.parser.Parser;
import org.apache.tika.parser.RecursiveParserWrapper;

import io.quarkus.arc.runtime.BeanContainer;
import io.quarkus.runtime.annotations.Recorder;
import io.quarkus.tika.TikaParseException;
import io.quarkus.tika.TikaParser;

@Recorder
public class TikaRecorder {

    public void initTikaParser(BeanContainer container, TikaConfiguration config, String tikaJsonConfiguration) {
        TikaParser parser = initializeParser(config, tikaJsonConfiguration);
        TikaParserProducer producer = container.beanInstance(TikaParserProducer.class);
        producer.initialize(parser);
    }

    private TikaParser initializeParser(TikaConfiguration config, String tikaJsonConfiguration) {
        TikaLoader loader;
        Parser nativeParser;

        try (InputStream stream = getTikaConfigStream(config, tikaJsonConfiguration)) {
            ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
            loader = TikaLoader.load(TikaJsonConfig.load(stream), classLoader);
            // AutoDetectParser built from the configured parsers and detectors
            nativeParser = loader.loadAutoDetectParser();
        } catch (TikaParseException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new TikaParseException("Invalid Tika JSON configuration", ex);
        }

        // AutoDetectParser is used by default but it is wrapped
        // by RecursiveParserWrapper if the appending of the embedded content is disabled
        if (!config.appendEmbeddedContent()) {
            // the recursive parser will catch the embedded exceptions by default
            nativeParser = new RecursiveParserWrapper(nativeParser, true);
        }
        return new TikaParser(nativeParser, config.appendEmbeddedContent(), loader);
    }

    private static InputStream getTikaConfigStream(TikaConfiguration config, String tikaJsonConfiguration) {
        if (config.tikaConfigPath().isPresent()) {
            String path = config.tikaConfigPath().get();
            if (path.toLowerCase(Locale.ROOT).endsWith(".xml")) {
                throw new TikaParseException("quarkus.tika.tika-config-path points to an XML file (" + path
                        + "). Apache Tika 4 no longer supports XML configuration: convert it to a JSON "
                        + "configuration file such as tika-config.json");
            }
            InputStream is = Thread.currentThread().getContextClassLoader().getResourceAsStream(path);
            if (is == null) {
                throw new TikaParseException("Tika configuration can not be found at " + path);
            }
            return is;
        }
        return new ByteArrayInputStream(tikaJsonConfiguration.getBytes(StandardCharsets.UTF_8));
    }
}
