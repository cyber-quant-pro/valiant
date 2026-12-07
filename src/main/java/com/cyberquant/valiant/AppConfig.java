package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.management.ApplicationDescriptor;
import com.cyberquant.valiant.management.ConfigSchemaProvider;
import com.cyberquant.valiant.management.ConfigSnapshot;
import com.cyberquant.valiant.management.ConfigStore;
import com.cyberquant.valiant.management.ConfigStore.ConfigStoreException;
import com.cyberquant.valiant.management.ConfigValidationResult;
import com.cyberquant.valiant.management.ConfigValidationResult.ConfigValidationError;
import com.cyberquant.valiant.management.ConfigValidator;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.utils.WebhookNotifier;
import com.cyberquant.valiant.web.WebApiServerConfig;
import org.apache.commons.lang3.StringUtils;

import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.OptionalInt;

/** 本次启动读取的配置。外置文件可在运行期间独立更新。 */
final class AppConfig {
    static final String LIVE = "real";
    static final String REPLAY = "test";

    private static final String IN_MEMORY = "in-memory";
    private static final String TRADING_WEB_ENABLED = "enableWebServer";
    private static final String TRADING_WEB_TOKEN = "webAuthToken";

    final String name;
    final ApplicationDescriptor descriptor;
    final JSONObject values;
    final ConfigStore store;
    final ConfigSchemaProvider schema;
    final String loadError;
    final String storedVersion;

    static URL defaultTemplate() {
        return ClassLoader.getSystemResource("appConfig.json");
    }

    AppConfig(String name, JSONObject values) {
        this.name = name;
        this.descriptor = describe(name);
        if (values == null) {
            throw new IllegalArgumentException("config is null");
        }
        this.values = values;
        this.store = null;
        this.schema = null;
        this.storedVersion = IN_MEMORY;
        this.loadError = null;
    }

    AppConfig(String name, URL template, ConfigSchemaProvider schema, ConfigValidator validator) {
        this.name = name;
        this.descriptor = describe(name);
        this.schema = schema;
        this.store = ConfigStore.forApplication(descriptor.instanceId(), validatorWithPlatformRules(validator));

        ConfigSnapshot snapshot;
        try {
            snapshot = store.initializeIfMissing(template);
        } catch (ConfigStoreException loadFailure) {
            // 有现存版本时，管理接口可以通过 If-Match 修复损坏的文件。
            try {
                this.storedVersion = store.currentVersion();
            } catch (ConfigStoreException unavailable) {
                throw loadFailure;
            }
            this.values = new JSONObject();
            this.loadError = StringUtils.defaultIfBlank(loadFailure.getMessage(), loadFailure.getClass().getSimpleName());
            return;
        }
        this.values = snapshot.config();
        this.storedVersion = snapshot.version();
        this.loadError = null;
    }

    String location() {
        return store == null ? IN_MEMORY : store.configPath().toString();
    }

    String runMode() {
        return Objects.requireNonNullElse(values.getString("pattern"), LIVE);
    }

    void requireConnectionInfo() {
        if (values.getJSONObject("connectInfo") == null) {
            throw new IllegalStateException("connectInfo is null");
        }
    }

    boolean useMd() {
        return Objects.requireNonNullElse(values.getBoolean("useMd"), true);
    }

    boolean useTd() {
        return Boolean.TRUE.equals(values.getBoolean("useTd"));
    }

    OptionalInt orderCancelTimeoutSeconds() {
        return optionalInteger("orderTimeOut");
    }

    OptionalInt accountRefreshIntervalSeconds() {
        return optionalInteger("refreshPeriod");
    }

    private OptionalInt optionalInteger(String key) {
        return values.containsKey(key) ? OptionalInt.of(values.getInteger(key)) : OptionalInt.empty();
    }

    String replayDataPath() {
        String path = values.getString("dataPath");
        if (StringUtils.isBlank(path)) {
            throw new IllegalArgumentException("dataPath is empty");
        }
        return path;
    }

    BarType replayBarType() {
        return BarType.valueOf(values.getString("barType"));
    }

    boolean tradingServerEnabled() {
        return Boolean.TRUE.equals(values.getBoolean(TRADING_WEB_ENABLED));
    }

    String tradingWebToken() {
        return values.getString(TRADING_WEB_TOKEN);
    }

    WebApiServerConfig tradingServerConfig() {
        Integer port = values.getInteger("webServerPort");
        String address = values.getString("webServerBindAddress");
        if (port == null && StringUtils.isBlank(address)) {
            return WebApiServerConfig.trading();
        }
        int fixedPort = port == null ? WebApiServerConfig.trading().firstPort() : port;
        return WebApiServerConfig.trading(fixedPort, StringUtils.defaultIfBlank(address, "127.0.0.1"));
    }

    WebApiServerConfig managementServerConfig(WebApiServerConfig override) {
        String configured = setting("valiant.management.port", null);
        if (configured == null) {
            return null;
        }
        if (store == null) {
            throw new IllegalStateException("ManagementWebApi requires an external ConfigStore entry point");
        }
        int port;
        try {
            port = Integer.parseInt(configured);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("valiant.management.port must be an integer", e);
        }
        if (override != null) {
            return override;
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalStateException("valiant.management.port must be between 1 and 65535");
        }
        return WebApiServerConfig.fixed(port, 4, 100, "management-web-api");
    }

    String managementWebToken() {
        String token = setting("valiant.management.token", null);
        if (token == null || token.length() < 32) {
            throw new IllegalStateException("valiant.management.token must contain at least 32 characters");
        }
        return token;
    }

    private static ApplicationDescriptor describe(String name) {
        if (StringUtils.isBlank(name)) {
            throw new IllegalArgumentException("app name is null");
        }
        String applicationId = setting("valiant.application.id", name);
        String instanceId = setting("valiant.instance.id", name);
        String applicationVersion = setting("valiant.application.version", null);
        return new ApplicationDescriptor(applicationId, instanceId, applicationVersion,
            App.class.getPackage().getImplementationVersion(), 1, "1", List.of("metadata", "health",
            "config.read", "config.validate", "config.write", "config.revisions", "config.rollback",
            "logs.files", "logs.tail", "logs.download", "logs.stream"));
    }

    private static String setting(String propertyName, String fallback) {
        String property = System.getProperty(propertyName);
        if (StringUtils.isNotBlank(property)) {
            return property;
        }
        String environmentName = propertyName.toUpperCase(Locale.ROOT).replace('.', '_');
        return StringUtils.defaultIfBlank(System.getenv(environmentName), fallback);
    }

    private static ConfigValidator validatorWithPlatformRules(ConfigValidator applicationValidator) {
        ConfigValidator delegate = applicationValidator == null ? ConfigValidator.acceptingAll() : applicationValidator;
        return candidate -> {
            List<ConfigValidationError> errors = new ArrayList<>();
            if (Boolean.TRUE.equals(candidate.getBoolean(TRADING_WEB_ENABLED))) {
                String token = candidate.getString(TRADING_WEB_TOKEN);
                if (token == null || token.length() < 32) {
                    errors.add(new ConfigValidationError("$.webAuthToken", "WEB_AUTH_TOKEN_TOO_SHORT",
                        "webAuthToken must contain at least 32 characters when enableWebServer is true"));
                }
            }
            errors.addAll(WebhookNotifier.validateConfiguration(candidate));
            ConfigValidationResult result = delegate.validate(candidate);
            if (result == null) {
                throw new IllegalStateException("application config validator returned null");
            }
            errors.addAll(result.errors());
            return errors.isEmpty() ? ConfigValidationResult.success() : ConfigValidationResult.failure(errors);
        };
    }
}
