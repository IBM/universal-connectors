package com.softwareag.adabas.auditing.logstash;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.logstash.plugins.ConfigurationImpl;
import org.logstash.plugins.PluginUtil;

import co.elastic.logstash.api.Configuration;
import co.elastic.logstash.api.Context;
import co.elastic.logstash.api.Filter;
import co.elastic.logstash.api.LogstashPlugin;

/**
 * Checks what Logstash needs to load the filter, so that a change that breaks the loading fails here and
 * not first in a pipeline. Logstash finds the class by the name in {@link LogstashPlugin} and creates it
 * by reflection with the public constructor {@code (String, Configuration, Context)}
 * ({@code AbstractPluginCreator.instantiateAndValidate}); a missing constructor ends the pipeline with
 * {@code NoSuchMethodException}, not a compile error. Then it validates the settings against
 * {@link Filter#configSchema()}.
 */
public class AdabasGuardiumFilterPluginContractTest {

    /** Name of the filter in the pipeline configuration, see README and the gemspec. */
    private static final String PLUGIN_NAME = "adabas_guardium_filter";

    @Test
    public void isAFilterWithThePluginName() {
        Assertions.assertTrue(Filter.class.isAssignableFrom(AdabasGuardiumFilter.class));
        Assertions.assertTrue(Modifier.isPublic(AdabasGuardiumFilter.class.getModifiers()));
        LogstashPlugin annotation = AdabasGuardiumFilter.class.getAnnotation(LogstashPlugin.class);
        Assertions.assertNotNull(annotation, "@LogstashPlugin is missing");
        Assertions.assertEquals(PLUGIN_NAME, annotation.name());
    }

    @Test
    public void hasTheConstructorThatLogstashCalls() throws ReflectiveOperationException {
        Constructor<AdabasGuardiumFilter> constructor = logstashConstructor();
        Assertions.assertTrue(Modifier.isPublic(constructor.getModifiers()));

        AdabasGuardiumFilter filter = constructor.newInstance("filter-id", new ConfigurationImpl(Map.of()),
                (Context) null);
        Assertions.assertEquals("filter-id", filter.getId());
    }

    @Test
    public void sourceSettingIsValid() throws ReflectiveOperationException {
        Configuration config = new ConfigurationImpl(Map.of("source", "adabas-auditing"));
        AdabasGuardiumFilter filter = logstashConstructor().newInstance("filter-id", config, (Context) null);

        List<String> errors = PluginUtil.doValidateConfig(filter, config);
        Assertions.assertTrue(errors.isEmpty(), () -> "settings not in configSchema(): " + errors);
    }

    @Test
    public void unknownSettingIsRejected() throws ReflectiveOperationException {
        Configuration config = new ConfigurationImpl(Map.of("noSuchSetting", "x"));
        AdabasGuardiumFilter filter = logstashConstructor().newInstance("filter-id", config, (Context) null);

        Assertions.assertFalse(PluginUtil.doValidateConfig(filter, config).isEmpty());
    }

    /** The constructor that Logstash looks up, exactly as it does; fails the test if it is missing. */
    private static Constructor<AdabasGuardiumFilter> logstashConstructor() {
        try {
            return AdabasGuardiumFilter.class.getConstructor(String.class, Configuration.class, Context.class);
        } catch (NoSuchMethodException e) {
            return Assertions.fail("Logstash needs the public constructor (String id, Configuration config, "
                    + "Context context); without it the pipeline cannot load the filter", e);
        }
    }
}
