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
 *    Richard Maxwell - worker start-up and termination tests
 *******************************************************************************/

package org.eclipse.paho.mqttv5.client.internal;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.paho.mqttv5.client.MqttAsyncClient;
import org.eclipse.paho.mqttv5.client.MqttToken;
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.packet.MqttConnect;
import org.eclipse.paho.mqttv5.common.packet.MqttPingReq;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Start-up and termination of the MQTT v5 worker threads ({@link CommsSender},
 * {@link CommsReceiver}) and disposal of {@link ClientState}, without a broker.
 * <p>
 * start() must not wait for ever for a worker that cannot run, and must honour
 * an interrupt; stop() must not return while the worker is still active; a
 * worker that is still running after {@link ClientState#close()} must not fail
 * with a NullPointerException. Each test uses a client that never connects; its
 * comms objects are reached by reflection.
 * <p>
 * Where an unfixed client blocks a thread for ever, the test runs it on a daemon
 * thread, fails after {@link #DEADLINE} ms and leaves the thread behind.
 */
public class CommsWorkerLifecycleTest {

	private static final long DEADLINE = 5000;
	private static final String CLIENT_ID = "lifecycle-test";

	private MqttAsyncClient client;
	private ClientComms comms;
	private ClientState state;
	private CommsTokenStore tokenStore;
	private final List<ExecutorService> executors = new ArrayList<ExecutorService>();
	private final List<CountDownLatch> releases = new ArrayList<CountDownLatch>();

	@Before
	public void setUp() throws Exception {
		client = new MqttAsyncClient("tcp://127.0.0.1:1", CLIENT_ID, new MemoryPersistence());
		comms = (ClientComms) field(client, MqttAsyncClient.class, "comms");
		state = (ClientState) comms.getClientState();
		tokenStore = (CommsTokenStore) field(comms, ClientComms.class, "tokenStore");
	}

	@After
	public void tearDown() {
		for (CountDownLatch release : releases) {
			release.countDown();
		}
		for (ExecutorService executor : executors) {
			executor.shutdownNow();
		}
	}

	/** stop() on a sender that is writing must wait until it has ended (executor). */
	@Test
	public void senderStopWaitsForWritingSenderOnExecutor() throws Exception {
		senderStopWaitsForWritingSender(newExecutor());
	}

	/** stop() on a sender that is writing must wait until it has ended (own thread). */
	@Test
	public void senderStopWaitsForWritingSenderOnOwnThread() throws Exception {
		senderStopWaitsForWritingSender(null);
	}

	private void senderStopWaitsForWritingSender(ExecutorService executor) throws Exception {
		final CountDownLatch writing = new CountDownLatch(1);
		final CountDownLatch release = newRelease();
		OutputStream heldOutput = new OutputStream() {
			@Override
			public void write(int b) {
				writing.countDown();
				awaitUninterruptibly(release);
			}
		};
		final CommsSender sender = new CommsSender(comms, state, tokenStore, heldOutput);
		sender.start("MQTT Snd: " + CLIENT_ID, executor);
		state.send(connectPacket(), new MqttToken(CLIENT_ID));
		assertTrue("the sender did not start writing", writing.await(DEADLINE, TimeUnit.MILLISECONDS));

		Thread stopper = daemon("stopper", new Runnable() {
			public void run() {
				sender.stop();
			}
		});
		stopper.join(500);
		assertTrue("stop() returned while the sender was still writing", stopper.isAlive());

		release.countDown();
		stopper.join(DEADLINE);
		assertFalse("stop() did not return after the sender ended", stopper.isAlive());
		assertFalse("the sender reports running after stop()", sender.isRunning());
	}

	/** stop() on an idle sender returns promptly (executor and own thread). */
	@Test
	public void senderStopReturnsPromptlyWhenIdle() throws Exception {
		for (ExecutorService executor : new ExecutorService[] { newExecutor(), null }) {
			final CommsSender sender = new CommsSender(comms, state, tokenStore, new OutputStream() {
				@Override
				public void write(int b) {
				}
			});
			sender.start("MQTT Snd: " + CLIENT_ID, executor);
			assertTrue("the sender did not start", sender.isRunning());
			long started = System.nanoTime();
			sender.stop();
			long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
			assertTrue("stop() of an idle sender took " + elapsed + " ms", elapsed < 2000);
			assertFalse("the sender reports running after stop()", sender.isRunning());
		}
	}

	/**
	 * start() must report a receiver whose task was cancelled before it ran,
	 * instead of waiting for it for ever.
	 */
	@Test
	public void receiverStartFailsWhenTaskIsCancelledBeforeItRuns() throws Exception {
		ExecutorService cancelling = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
				new LinkedBlockingQueue<Runnable>()) {
			@Override
			public Future<?> submit(Runnable task) {
				FutureTask<Void> future = new FutureTask<Void>(task, null);
				future.cancel(false);
				return future;
			}
		};
		executors.add(cancelling);
		final CommsReceiver receiver = new CommsReceiver(comms, state, tokenStore,
				new ByteArrayInputStream(new byte[0]));
		Outcome outcome = startOnDaemon(receiver, cancelling);

		outcome.thread.join(DEADLINE);
		if (outcome.thread.isAlive()) {
			outcome.thread.interrupt();
			fail("start() did not return for a receiver whose task was cancelled before it ran");
		}
		assertTrue("start() did not report the cancelled receiver: " + outcome.error.get(),
				outcome.error.get() instanceof MqttException);
		assertFalse("the cancelled receiver reports running", receiver.isRunning());
	}

	/**
	 * start() waiting for a receiver that has not run yet must end when its
	 * thread is interrupted, and keep the interrupt status.
	 */
	@Test
	public void receiverStartEndsWhenInterrupted() throws Exception {
		ExecutorService busy = newExecutor();
		final CountDownLatch release = newRelease();
		busy.submit(new Runnable() {
			public void run() {
				awaitUninterruptibly(release);
			}
		});
		final CommsReceiver receiver = new CommsReceiver(comms, state, tokenStore,
				new ByteArrayInputStream(new byte[0]));
		Outcome outcome = startOnDaemon(receiver, busy);

		outcome.thread.join(300);
		assertTrue("start() returned before the receiver could run", outcome.thread.isAlive());
		outcome.thread.interrupt();
		outcome.thread.join(DEADLINE);
		assertFalse("start() did not end when its thread was interrupted", outcome.thread.isAlive());
		Throwable error = outcome.error.get();
		assertTrue("start() did not report the interrupt: " + error, error instanceof MqttException);
		assertTrue("the cause is not the InterruptedException: " + error.getCause(),
				error.getCause() instanceof InterruptedException);
		assertTrue("start() did not restore the interrupt status", outcome.interrupted.get());

		release.countDown();
		busy.shutdown();
		assertTrue("the executor did not terminate", busy.awaitTermination(DEADLINE, TimeUnit.MILLISECONDS));
		assertFalse("the receiver runs although its start was given up", receiver.isRunning());
	}

	/** get() after close() must report that there is no work instead of failing. */
	@Test
	public void clientStateGetReturnsNullAfterClose() throws Exception {
		state.close();
		final AtomicReference<Object> result = new AtomicReference<Object>("not called");
		final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
		Thread getter = daemon("getter", new Runnable() {
			public void run() {
				try {
					result.set(state.get());
				} catch (Throwable e) {
					error.set(e);
				}
			}
		});
		getter.join(DEADLINE);
		assertFalse("get() after close() did not return", getter.isAlive());
		assertNull("get() after close() failed: " + error.get(), error.get());
		assertNull("get() after close() returned work", result.get());
	}

	/** A sender that reports a packet as sent after close() must not fail. */
	@Test
	public void clientStateNotifySentAfterCloseDoesNotFail() throws Exception {
		state.close();
		try {
			state.notifySent(new MqttPingReq());
		} catch (NullPointerException e) {
			throw new AssertionError("notifySent() after close() failed", e);
		}
	}

	// ----------------------------------------------------------------------------------------

	private static final class Outcome {
		Thread thread;
		final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
		final AtomicBoolean interrupted = new AtomicBoolean();
	}

	private static Outcome startOnDaemon(final CommsReceiver receiver, final ExecutorService executor) {
		final Outcome outcome = new Outcome();
		outcome.thread = daemon("starter", new Runnable() {
			public void run() {
				try {
					receiver.start("MQTT Rec: " + CLIENT_ID, executor);
				} catch (Throwable e) {
					outcome.error.set(e);
					outcome.interrupted.set(Thread.currentThread().isInterrupted());
				}
			}
		});
		return outcome;
	}

	private ExecutorService newExecutor() {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		executors.add(executor);
		return executor;
	}

	private CountDownLatch newRelease() {
		CountDownLatch release = new CountDownLatch(1);
		releases.add(release);
		return release;
	}

	private static MqttConnect connectPacket() {
		return new MqttConnect(CLIENT_ID, 5, true, 60, new MqttProperties(), new MqttProperties());
	}

	private static void awaitUninterruptibly(CountDownLatch latch) {
		boolean interrupted = false;
		while (true) {
			try {
				latch.await();
				break;
			} catch (InterruptedException e) {
				interrupted = true;
			}
		}
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	private static Thread daemon(String name, Runnable task) {
		Thread thread = new Thread(task, "lifecycle-test-" + name);
		thread.setDaemon(true);
		thread.start();
		return thread;
	}

	private static Object field(Object target, Class<?> type, String name) throws Exception {
		Field field = type.getDeclaredField(name);
		field.setAccessible(true);
		return field.get(target);
	}
}
