package io.jenkins.plugins.onmonit;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import hudson.EnvVars;
import hudson.model.Run;
import jenkins.model.Jenkins;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.templateresolver.StringTemplateResolver;

public class ONTemplating {

    private static final Logger LOGGER = Logger.getLogger(ONTemplating.class.getName());

    /** The last template warned about for the deprecated otlpAuthHeader, so that it is not warned about per build. */
    private static final AtomicReference<String> WARNED_TEMPLATE = new AtomicReference<>();

    private static volatile TemplateEngine defaultTemplateEngine = null;
    private static volatile TemplateEngine configTemplateEngine = null;
    private static final YamlQuoting YAML_QUOTING = new YamlQuoting();

    TemplateEngine getDefaultTemplateEngine() {
        if (defaultTemplateEngine != null) {
            return defaultTemplateEngine;
        }
        final ClassLoaderTemplateResolver templateResolver = new ClassLoaderTemplateResolver(getClass().getClassLoader());
        templateResolver.setTemplateMode(TemplateMode.TEXT);
        templateResolver.setPrefix("io/jenkins/plugins/onmonit/");
        templateResolver.setSuffix(".tmpl");
        templateResolver.setCharacterEncoding(StandardCharsets.UTF_8.name());
        templateResolver.setCheckExistence(true);
        final TemplateEngine tEngine = new TemplateEngine();
        tEngine.setTemplateResolver(templateResolver);
        defaultTemplateEngine = tEngine;
        return defaultTemplateEngine;
    }

    TemplateEngine getStringTemplateEngine() {
        if (configTemplateEngine != null) {
            return configTemplateEngine;
        }
        final StringTemplateResolver templateResolver = new StringTemplateResolver();
        templateResolver.setTemplateMode(TemplateMode.TEXT);
        final TemplateEngine tEngine = new TemplateEngine();
        tEngine.setTemplateResolver(templateResolver);
        configTemplateEngine = tEngine;
        return configTemplateEngine;
    }

    String renderTemplate(Context context) {
        String template = ONMonitConfig.get().getOtelConfigTemplate();
        if (template.isEmpty()) {
            return getDefaultTemplateEngine().process("otel.yaml", context);
        } else {
            return getStringTemplateEngine().process(template, context);
        }
    }

    static boolean usesStandaloneAuthHeader(String template) {
        return template.contains("otlpAuthHeader}") && !template.contains("otlpAuthHeaderBefore");
    }

    private String trimSuffix(String original, String suffix) {
        if (original.endsWith(suffix)) {
            return original.substring(0, original.length() - suffix.length());
        }
        return original;
    }

    private String trimWithDefault(String original, String suffix, String _default) {
        String trimmed = trimSuffix(original, suffix);
        return trimmed.isEmpty() ? _default : trimSuffix(trimmed, "/");
    }

    public org.thymeleaf.context.Context getJobContext(final Run<?, ?> run, EnvVars environment, int port) {
        OtlpExporterSettings otlp = OtlpExporterSettings.resolve(environment);
        return getJobContext(run, environment, port, otlp, false);
    }

    org.thymeleaf.context.Context getJobContext(final Run<?, ?> run, EnvVars environment, int port,
            OtlpExporterSettings otlp, boolean debug) {
        return getJobContext(run, environment, port, otlp, new OtlpHeaders.LaunchHeaders(otlp.headers()), debug);
    }

    org.thymeleaf.context.Context getJobContext(final Run<?, ?> run, EnvVars environment, int port,
            OtlpExporterSettings otlp, OtlpHeaders.LaunchHeaders launchHeaders, boolean debug) {
        org.thymeleaf.context.Context context = new org.thymeleaf.context.Context();
        String pageUrl = Jenkins.get().getRootUrl() + run.getUrl();
        String serviceName = environment.get("OTEL_SERVICE_NAME");
        if (serviceName == null) {
            serviceName = ONMonitConfig.get().getOtelServiceName();
        }
        String jobName = environment.get("JOB_NAME");
        String jobBaseName = environment.get("JOB_BASE_NAME");
        context.setVariable("yaml", YAML_QUOTING);
        context.setVariable("JENKINS_URL", Jenkins.get().getRootUrl());
        context.setVariable("pageUrl", pageUrl);
        // Do not expose the original header inputs through a custom template's build-environment map.
        EnvVars templateEnvironment = new EnvVars(environment);
        templateEnvironment.remove("OTEL_EXPORTER_OTLP_HEADERS");
        templateEnvironment.remove("OTEL_EXPORTER_OTLP_METRICS_HEADERS");
        context.setVariable("env", templateEnvironment);
        context.setVariable("nePort", port);
        context.setVariable("debug", debug);
        context.setVariable("serviceName", serviceName);
        context.setVariable("jobName", jobName);
        context.setVariable("jobGroupName", trimWithDefault(jobName, jobBaseName, "-"));
        context.setVariable("otlpEndpoint", otlp.endpoint());
        context.setVariable("otlpProtocol", otlp.protocol().envValue());
        context.setVariable("otlpExporter", otlp.protocol().exporterName());
        context.setVariable("otlpEndpointKey", otlp.endpointKey());
        context.setVariable("otlpInsecure", otlp.insecure());
        context.setVariable("otlpEncoding", otlp.encoding());
        Map<String, OtlpHeaders.Reference> otlpHeaders = launchHeaders.references();
        String otlpHeadersYaml = OtlpHeaders.toYamlBlock(otlpHeaders);
        context.setVariable("otlpHeaders", otlpHeaders);
        context.setVariable("otlpHeadersYaml", otlpHeadersYaml);
        // Deprecated variables, kept for custom templates written against the old default.
        String template = ONMonitConfig.get().getOtelConfigTemplate();
        if (usesStandaloneAuthHeader(template)) {
            // The template uses otlpAuthHeader without otlpAuthHeaderBefore, e.g. "Authorization: '[[${otlpAuthHeader}]]'":
            // refer to the first header value, as before. Warn once per template, not on every build.
            if (!template.equals(WARNED_TEMPLATE.getAndSet(template))) {
                LOGGER.log(
                        Level.WARNING,
                        "The custom OTEL config template uses the deprecated otlpAuthHeader variable; "
                                + "use otlpHeadersYaml or otlpHeaders instead (logged once per template)");
            }
            context.setVariable("otlpAuthHeaderBefore", "");
            context.setVariable("otlpAuthHeader", otlpHeaders.values().stream().<Object>map(reference -> reference).findFirst().orElse(""));
        } else {
            // The old three-part line: the block alone renders every header.
            context.setVariable("otlpAuthHeaderBefore", otlpHeadersYaml);
            context.setVariable("otlpAuthHeader", "");
        }
        context.setVariable("otlpAuthHeaderAfter", "");
        return context;
    }

    public UrlContext getUrlContext(EnvVars environment) {
        String jobBaseName = environment.get("JOB_BASE_NAME");
        String jobName = environment.get("JOB_NAME");
        String jobGroup = trimWithDefault(jobName, jobBaseName, "-");
        String jobId = environment.get("BUILD_ID");
        return new UrlContext(jobGroup, jobName, jobId);
    }

    public static class UrlContext {
        private final String jobGroup;
        private final String jobName;
        private final String jobId;

        public UrlContext(String jobGroup, String jobName, String jobId) {
            this.jobGroup = jobGroup;
            this.jobName = jobName;
            this.jobId = jobId;
        }

        public String getJobGroup() {
            return jobGroup;
        }

        public String getJobName() {
            return jobName;
        }

        public String getJobId() {
            return jobId;
        }
    }

    public String getVisualisationUrl(String urlTemplate, Map<String, String> context) {
        String result = urlTemplate;
        for (Map.Entry<String, String> entry : context.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            result = result.replaceAll("\\{" + entry.getKey() + "\\}", URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return result;
    }

}
