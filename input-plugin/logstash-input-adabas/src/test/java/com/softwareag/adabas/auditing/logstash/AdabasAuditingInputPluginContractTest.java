package com.softwareag.adabas.auditing.logstash;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.logstash.plugins.ConfigurationImpl;
import org.logstash.plugins.PluginUtil;

import co.elastic.logstash.api.Configuration;
import co.elastic.logstash.api.Context;
import co.elastic.logstash.api.Input;
import co.elastic.logstash.api.LogstashPlugin;
import co.elastic.logstash.api.Password;

/**
 * Checks what Logstash needs to load the input, so that a change that breaks the loading fails here and
 * not first in a pipeline. Logstash finds the class by the name in {@link LogstashPlugin} and creates it
 * by reflection with the public constructor {@code (String, Configuration, Context)}
 * ({@code AbstractPluginCreator.instantiateAndValidate}); a missing constructor ends the pipeline with
 * {@code NoSuchMethodException}, not a compile error. Then it validates the settings against
 * {@link Input#configSchema()}.
 */
public class AdabasAuditingInputPluginContractTest {

    /** Name of the input in the pipeline configuration, see README and the gemspec. */
    private static final String PLUGIN_NAME = "adabas_auditing_input";

    @Test
    public void isAnInputWithThePluginName() {
        Assertions.assertTrue(Input.class.isAssignableFrom(AdabasAuditingInput.class));
        Assertions.assertTrue(Modifier.isPublic(AdabasAuditingInput.class.getModifiers()));
        LogstashPlugin annotation = AdabasAuditingInput.class.getAnnotation(LogstashPlugin.class);
        Assertions.assertNotNull(annotation, "@LogstashPlugin is missing");
        Assertions.assertEquals(PLUGIN_NAME, annotation.name());
    }

    @Test
    public void hasTheConstructorThatLogstashCalls() throws ReflectiveOperationException {
        Constructor<AdabasAuditingInput> constructor = logstashConstructor();
        Assertions.assertTrue(Modifier.isPublic(constructor.getModifiers()));

        AdabasAuditingInput input = constructor.newInstance("input-id", new ConfigurationImpl(Map.of("user", "user")),
                (Context) null);
        Assertions.assertEquals("input-id", input.getId());
    }

    @Test
    public void settingsOfTheReadmeExampleAreValid() throws ReflectiveOperationException {
        Map<String, Object> settings = Map.ofEntries(Map.entry("host", "broker.example.com"),
                Map.entry("port", 3930L), Map.entry("brokerClass", "AUD"), Map.entry("brokerServer", "SERVER"),
                Map.entry("brokerService", "SERVICE"), Map.entry("user", "user"), Map.entry("token", "token"),
                Map.entry("retryInterval", 5L), Map.entry("retryCount", 3L), Map.entry("waitTime", 60L),
                Map.entry("receiveLength", 32767L), Map.entry("compression", 0L), Map.entry("restURL", ""),
                Map.entry("captureFile", ""), Map.entry("metadataPath", ""));
        Configuration config = new ConfigurationImpl(settings);
        AdabasAuditingInput input = logstashConstructor().newInstance("input-id", config, (Context) null);

        List<String> errors = PluginUtil.doValidateConfig(input, config);
        Assertions.assertTrue(errors.isEmpty(), () -> "settings not in configSchema(): " + errors);
    }

    @Test
    public void userIsRequired() {
        Configuration config = new ConfigurationImpl(Map.of("token", "token"));

        InvocationTargetException e = Assertions.assertThrows(InvocationTargetException.class,
                () -> logstashConstructor().newInstance("input-id", config, (Context) null));
        Assertions.assertTrue(e.getCause() instanceof IllegalArgumentException, () -> String.valueOf(e.getCause()));
        Assertions.assertTrue(AdabasAuditingInput.USER_CONFIG.required(), "Logstash rejects a pipeline without user");
    }

    @Test
    public void tokenIsAPasswordSetting() throws ReflectiveOperationException {
        Assertions.assertEquals(Password.class, AdabasAuditingInput.TOKEN_CONFIG.type());
        // a token from the keystore comes as Password, one in the configuration as text
        for (Object token : List.of(new Password("secret"), "secret")) {
            Configuration config = new ConfigurationImpl(Map.of("user", "user", "token", token));
            Assertions.assertNotNull(logstashConstructor().newInstance("input-id", config, (Context) null));
        }
    }

    @Test
    public void unknownSettingIsRejected() throws ReflectiveOperationException {
        Configuration config = new ConfigurationImpl(Map.of("user", "user", "noSuchSetting", "x"));
        AdabasAuditingInput input = logstashConstructor().newInstance("input-id", config, (Context) null);

        Assertions.assertFalse(PluginUtil.doValidateConfig(input, config).isEmpty());
    }

    /** The constructor that Logstash looks up, exactly as it does; fails the test if it is missing. */
    private static Constructor<AdabasAuditingInput> logstashConstructor() {
        try {
            return AdabasAuditingInput.class.getConstructor(String.class, Configuration.class, Context.class);
        } catch (NoSuchMethodException e) {
            return Assertions.fail("Logstash needs the public constructor (String id, Configuration config, "
                    + "Context context); without it the pipeline cannot load the input", e);
        }
    }
}
