package org.hswebframework.web.starter.i18n;

import org.junit.jupiter.api.Test;
import org.springframework.context.support.ResourceBundleMessageSource;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class I18nConfigurationTest {
    @Test
    void defaultAndLocalizedResourcesRegisterTheSameExtensionlessBundle() {
        var source = (ResourceBundleMessageSource) new I18nConfiguration().autoResolveI18nMessageSource();
        source.setFallbackToSystemLocale(false);
        assertTrue(source.getBasenameSet().contains("i18n/bundle-registration/messages"));
        assertTrue(source.getBasenameSet().stream().noneMatch(name -> name.endsWith(".properties") || name.endsWith(".xml")));
        assertEquals("Default message", source.getMessage("bundle.registration", null, Locale.ENGLISH));
        assertEquals("中文消息", source.getMessage("bundle.registration", null, Locale.CHINESE));
        assertEquals("Default message", source.getMessage("bundle.registration", null, Locale.JAPANESE));
    }
}
