package io.jenkins.plugins.onmonit;

import hudson.AbortException;
import hudson.model.TaskListener;

import java.io.IOException;
import java.util.Map;

public interface RemoteOtelContribProcess extends RemoteProcess {

	/**
	 * Starts the process.
	 *
	 * @param listener for logging.
	 * @param config the config for the otel-contrib process.
	 */
	void start(TaskListener listener, String config) throws IOException, InterruptedException;

	/**
	 * Starts the process with additional environment entries containing literal OTLP header values.
	 * Providers must deliver these values to the collector without logging them or adding them to the config.
	 */
	default void start(TaskListener listener, String config, Map<String, String> headerEnvironment)
			throws IOException, InterruptedException {
		if (!headerEnvironment.isEmpty()) {
			throw new AbortException("The otel-contrib provider does not support passing OTLP headers in the environment");
		}
		start(listener, config);
	}

}
