package io.jenkins.plugins.onmonit.exec;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Keeps what a process prints until it prints its ready line, and nothing after that. The start-up only needs the
 * output to find the ready line, and to report it when the start fails. The launcher keeps copying the output of the
 * process until it ends, so keeping all of it would grow the controller's heap for as long as the process runs.
 */
final class StartupOutput extends OutputStream {

	private final byte[] readyLine;

	private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

	private boolean ready;

	StartupOutput(String readyLine) {
		this.readyLine = readyLine.getBytes(StandardCharsets.UTF_8);
	}

	@Override
	public void write(int b) {
		write(new byte[] {(byte) b}, 0, 1);
	}

	@Override
	public synchronized void write(byte[] b, int off, int len) {
		if (ready) {
			return;
		}
		buffer.write(b, off, len);
		// The ready line may be split over two writes, so look at the end of the buffer by that much more.
		ready = contains(buffer.toByteArray(), Math.max(0, buffer.size() - len - readyLine.length + 1));
	}

	private boolean contains(byte[] data, int from) {
		for (int i = from; i <= data.length - readyLine.length; i++) {
			int j = 0;
			while (j < readyLine.length && data[i + j] == readyLine[j]) {
				j++;
			}
			if (j == readyLine.length) {
				return true;
			}
		}
		return false;
	}

	/** Whether the ready line has been printed. */
	synchronized boolean isReady() {
		return ready;
	}

	/** The number of bytes kept. */
	synchronized int size() {
		return buffer.size();
	}

	@Override
	public synchronized String toString() {
		return buffer.toString(StandardCharsets.UTF_8);
	}

}
