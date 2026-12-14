/*******************************************************************************
 * Copyright (c) 2026 Richard Maxwell
 *
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * and Eclipse Distribution License v1.0 which accompany this distribution.
 *
 * The Eclipse Public License is available at
 *    https://www.eclipse.org/legal/epl-2.0
 * and the Eclipse Distribution License is available at
 *   https://www.eclipse.org/org/documents/edl-v10.php
 *
 * Contributors:
 *    Richard Maxwell - connection lifecycle tests
 *******************************************************************************/

package org.eclipse.paho.mqttv5.client.test.lifecycle;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttAsyncClient;
import org.eclipse.paho.mqttv5.client.MqttCallback;
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions;
import org.eclipse.paho.mqttv5.client.MqttDisconnectResponse;
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

/**
 * Connection lifecycle when the peer drops connections, against a scripted
 * peer on the loopback interface (no broker).
 * <p>
 * A failed connect must not leave its connection task or any worker running,
 * a client on a shared bounded executor must still connect after failed
 * attempts, and automatic reconnect must keep trying after reconnect attempts
 * that the peer drops. Each test runs with a shared executor passed to the
 * client and with the client's own threads.
 * <p>
 * The leaked-worker and reconnect checks also cover races that depend on
 * thread timing; they repeat the scenario, so a regression is very likely,
 * not certain, to be caught.
 */
@RunWith(Parameterized.class)
public class ConnectionLifecycleTest {

	private static final int POOL_THREADS = 6;
	private static final long CONNECT_DEADLINE = 4000;
	private static final long SETTLE_DEADLINE = 3000;
	private static final long RECONNECT_DEADLINE = 30000;
	private static final byte[] CONNACK = { 0x20, 3, 0, 0, 0 };
	private static final String INTERNAL = "org.eclipse.paho.mqttv5.client.internal.";

	@Parameters(name = "{0}")
	public static Collection<Object[]> parameters() {
		return Arrays.asList(new Object[][] { { "shared executor", Boolean.TRUE }, { "own threads", Boolean.FALSE } });
	}

	private final String variant;
	private final boolean sharedExecutor;
	private final List<MqttAsyncClient> clients = new ArrayList<MqttAsyncClient>();
	private ScheduledThreadPoolExecutor executor;
	private ScriptedPeer peer;

	public ConnectionLifecycleTest(String variant, boolean sharedExecutor) {
		this.variant = variant;
		this.sharedExecutor = sharedExecutor;
	}

	@After
	public void tearDown() {
		for (MqttAsyncClient client : clients) {
			try {
				client.disconnectForcibly(100, 1000, false);
			} catch (Throwable ignored) {
				// already disconnected
			}
		}
		if (peer != null) {
			peer.close();
		}
		if (executor != null) {
			executor.shutdownNow();
		}
	}

	/**
	 * A peer that closes every connection at once: each connect fails, and no
	 * connection task stays blocked in CommsReceiver.start and no worker of the
	 * client stays running.
	 */
	@Test
	public void connectFailsCleanlyWhenPeerClosesImmediately() throws Exception {
		peer = new ScriptedPeer();
		for (int attempt = 1; attempt <= 10; attempt++) {
			peer.script.add(Behaviour.DROP);
			String clientId = "lifecycle-drop-" + attempt + "-" + suffix();
			MqttAsyncClient client = newClient(clientId);
			try {
				client.connect(options(false)).waitForCompletion(CONNECT_DEADLINE);
				fail("connect to a peer that closes the connection succeeded");
			} catch (MqttException expected) {
				// the connection was lost
			}
			assertNoLeftovers(clientId, "attempt " + attempt);
			client.close(true);
		}
		assertEquals("connections accepted by the peer", 10, peer.accepted.get());
		assertTrue("peer failure: " + peer.failure.get(), peer.failure.get() == null);
	}

	/**
	 * Failed and healthy connects alternate: every healthy connect succeeds, and
	 * no failed attempt leaves a connection task or worker behind (on a shared
	 * executor this would hold one of its threads).
	 */
	@Test
	public void healthyConnectsSucceedAfterFailedAttempts() throws Exception {
		peer = new ScriptedPeer();
		for (int round = 1; round <= 6; round++) {
			peer.script.add(Behaviour.DROP);
			String failedId = "lifecycle-failed-" + round + "-" + suffix();
			MqttAsyncClient failed = newClient(failedId);
			try {
				failed.connect(options(false)).waitForCompletion(CONNECT_DEADLINE);
				fail("connect to a peer that closes the connection succeeded");
			} catch (MqttException expected) {
				// the connection was lost
			}
			assertNoLeftovers(failedId, "round " + round);
			failed.close(true);

			peer.script.add(Behaviour.HOLD);
			MqttAsyncClient healthy = newClient("lifecycle-healthy-" + round + "-" + suffix());
			try {
				healthy.connect(options(false)).waitForCompletion(CONNECT_DEADLINE);
			} catch (MqttException e) {
				throw new AssertionError("round " + round + ": healthy connect failed (" + poolState() + ")", e);
			}
			healthy.disconnectForcibly(100, 1000, false);
			healthy.close(true);
		}
		assertTrue("peer failure: " + peer.failure.get(), peer.failure.get() == null);
	}

	/**
	 * After the connection is lost, the peer drops three reconnect attempts and
	 * then accepts: automatic reconnect must keep trying and reconnect.
	 */
	@Test
	public void automaticReconnectSucceedsAfterDroppedAttempts() throws Exception {
		peer = new ScriptedPeer();
		peer.script.add(Behaviour.HEALTHY_THEN_DROP);
		peer.script.add(Behaviour.DROP);
		peer.script.add(Behaviour.DROP);
		peer.script.add(Behaviour.DROP);
		peer.script.add(Behaviour.HOLD);
		Events events = new Events();
		MqttAsyncClient client = newClient("lifecycle-reconnect-" + suffix());
		client.setCallback(events);
		client.connect(options(true)).waitForCompletion(CONNECT_DEADLINE);

		long end = System.currentTimeMillis() + RECONNECT_DEADLINE;
		while (System.currentTimeMillis() < end && events.reconnects.get() == 0) {
			Thread.sleep(50);
		}
		assertTrue("peer failure: " + peer.failure.get(), peer.failure.get() == null);
		assertEquals("initial connections", 1, events.initial.get());
		assertTrue("no automatic reconnect within " + RECONNECT_DEADLINE / 1000 + " s; peer accepted "
				+ peer.accepted.get() + " connections; " + poolState(), events.reconnects.get() > 0);
	}

	// ----------------------------------------------------------------------------------------

	private MqttAsyncClient newClient(String clientId) throws MqttException {
		if (sharedExecutor && executor == null) {
			final AtomicInteger n = new AtomicInteger();
			executor = new ScheduledThreadPoolExecutor(POOL_THREADS, new ThreadFactory() {
				public Thread newThread(Runnable r) {
					Thread t = new Thread(r, "lifecycle-pool-" + n.incrementAndGet());
					t.setDaemon(true);
					return t;
				}
			});
		}
		MqttAsyncClient client = sharedExecutor
				? new MqttAsyncClient(peer.uri(), clientId, new MemoryPersistence(), null, (ScheduledExecutorService) executor)
				: new MqttAsyncClient(peer.uri(), clientId, new MemoryPersistence());
		clients.add(client);
		return client;
	}

	private static MqttConnectionOptions options(boolean reconnect) {
		MqttConnectionOptions options = new MqttConnectionOptions();
		options.setAutomaticReconnect(reconnect);
		if (reconnect) {
			options.setAutomaticReconnectDelay(1, 2);
		}
		options.setConnectionTimeout(10);
		options.setKeepAliveInterval(60);
		return options;
	}

	/**
	 * Waits until the failed client has no connection task blocked in
	 * CommsReceiver.start and, on the shared executor, no busy thread, or on its
	 * own threads, no live worker thread.
	 */
	private void assertNoLeftovers(String clientId, String where) throws InterruptedException {
		long end = System.currentTimeMillis() + SETTLE_DEADLINE;
		String leftover;
		do {
			leftover = leftover(clientId);
			if (leftover == null) {
				return;
			}
			Thread.sleep(20);
		} while (System.currentTimeMillis() < end);
		fail(variant + ", " + where + ": " + leftover + " " + SETTLE_DEADLINE + " ms after the failed connect");
	}

	private String leftover(String clientId) {
		for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
			Thread t = e.getKey();
			if (!t.isAlive()) {
				continue;
			}
			if (t.getName().equals("MQTT Con: " + clientId)) {
				for (StackTraceElement frame : e.getValue()) {
					if (frame.getClassName().equals(INTERNAL + "CommsReceiver") && frame.getMethodName().equals("start")) {
						return "connection task blocked in CommsReceiver.start";
					}
				}
			}
			if (!sharedExecutor && (t.getName().equals("MQTT Rec: " + clientId) || t.getName().equals("MQTT Snd: " + clientId)
					|| t.getName().equals("MQTT Call: " + clientId) || t.getName().equals("MQTT Con: " + clientId))) {
				return "thread '" + t.getName() + "' still alive";
			}
		}
		if (sharedExecutor && executor.getActiveCount() > 0) {
			return "executor threads still busy (" + poolState() + ")";
		}
		return null;
	}

	private String poolState() {
		return executor == null ? variant
				: "executor active=" + executor.getActiveCount() + "/" + POOL_THREADS + " queued=" + executor.getQueue().size();
	}

	private static String suffix() {
		return Long.toString(System.nanoTime() % 100000);
	}

	private static final class Events implements MqttCallback {
		final AtomicInteger initial = new AtomicInteger();
		final AtomicInteger reconnects = new AtomicInteger();

		public void connectComplete(boolean reconnect, String serverURI) {
			(reconnect ? reconnects : initial).incrementAndGet();
		}

		public void disconnected(MqttDisconnectResponse response) {
		}

		public void mqttErrorOccurred(MqttException exception) {
		}

		public void messageArrived(String topic, MqttMessage message) {
		}

		public void deliveryComplete(IMqttToken token) {
		}

		public void authPacketArrived(int reasonCode, MqttProperties properties) {
		}
	}

	private enum Behaviour {
		/** Close the connection at once. */
		DROP,
		/** Accept CONNECT with a CONNACK and keep the connection until the client closes it. */
		HOLD,
		/** Accept CONNECT with a CONNACK, then close the connection after 300 ms. */
		HEALTHY_THEN_DROP
	}

	/**
	 * Loopback peer that serves the n-th accepted connection with the n-th
	 * scripted behaviour, and HOLD once the script is used up.
	 */
	private static final class ScriptedPeer {
		final ServerSocket server;
		final Queue<Behaviour> script = new ConcurrentLinkedQueue<Behaviour>();
		final AtomicInteger accepted = new AtomicInteger();
		final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
		volatile boolean closed;

		ScriptedPeer() throws IOException {
			server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
			daemon("lifecycle-peer", new Runnable() {
				public void run() {
					acceptLoop();
				}
			});
		}

		String uri() {
			return "tcp://127.0.0.1:" + server.getLocalPort();
		}

		void acceptLoop() {
			while (!closed) {
				try {
					final Socket socket = server.accept();
					accepted.incrementAndGet();
					Behaviour next = script.poll();
					final Behaviour behaviour = next == null ? Behaviour.HOLD : next;
					daemon("lifecycle-peer-connection", new Runnable() {
						public void run() {
							serve(socket, behaviour);
						}
					});
				} catch (IOException e) {
					if (!closed) {
						failure.compareAndSet(null, e);
					}
				}
			}
		}

		void serve(Socket socket, Behaviour behaviour) {
			try {
				if (behaviour == Behaviour.DROP) {
					return;
				}
				socket.setSoTimeout(1000);
				readConnect(socket.getInputStream());
				socket.getOutputStream().write(CONNACK);
				socket.getOutputStream().flush();
				if (behaviour == Behaviour.HEALTHY_THEN_DROP) {
					Thread.sleep(300);
					return;
				}
				InputStream in = socket.getInputStream();
				long end = System.currentTimeMillis() + 60000;
				while (!closed && System.currentTimeMillis() < end) {
					try {
						if (in.read() < 0) {
							return;
						}
					} catch (SocketTimeoutException ignored) {
						// keep holding the connection
					}
				}
			} catch (IOException e) {
				// the client closed or reset the connection
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				try {
					socket.close();
				} catch (IOException ignored) {
					// closing
				}
			}
		}

		static void readConnect(InputStream in) throws IOException {
			int header = in.read();
			if (header < 0 || header >> 4 != 1) {
				throw new IOException("expected CONNECT, got header " + header);
			}
			int length = 0;
			int multiplier = 1;
			int b;
			do {
				b = in.read();
				if (b < 0 || multiplier > 2097152) {
					throw new IOException("bad remaining length");
				}
				length += (b & 127) * multiplier;
				multiplier *= 128;
			} while ((b & 128) != 0);
			byte[] body = new byte[length];
			int offset = 0;
			while (offset < length) {
				int read = in.read(body, offset, length - offset);
				if (read < 0) {
					throw new EOFException("truncated CONNECT");
				}
				offset += read;
			}
		}

		void close() {
			closed = true;
			try {
				server.close();
			} catch (IOException ignored) {
				// closing
			}
		}

		private static void daemon(String name, Runnable task) {
			Thread thread = new Thread(task, name);
			thread.setDaemon(true);
			thread.start();
		}
	}
}
