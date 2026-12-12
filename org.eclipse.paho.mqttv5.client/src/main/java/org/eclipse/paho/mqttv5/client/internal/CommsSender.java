/*******************************************************************************
 * Copyright (c) 2009, 2019 IBM Corp.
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
 *    Dave Locke - initial API and implementation and/or initial documentation
 */
package org.eclipse.paho.mqttv5.client.internal;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import org.eclipse.paho.mqttv5.client.MqttClientException;
import org.eclipse.paho.mqttv5.client.MqttToken;
import org.eclipse.paho.mqttv5.client.logging.Logger;
import org.eclipse.paho.mqttv5.client.logging.LoggerFactory;
import org.eclipse.paho.mqttv5.client.wire.MqttOutputStream;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.packet.MqttAck;
import org.eclipse.paho.mqttv5.common.packet.MqttDisconnect;
import org.eclipse.paho.mqttv5.common.packet.MqttWireMessage;


public class CommsSender implements Runnable {
	private static final String CLASS_NAME = CommsSender.class.getName();
	private Logger log = LoggerFactory.getLogger(LoggerFactory.MQTT_CLIENT_MSG_CAT, CLASS_NAME);

	//Sends MQTT packets to the server on its own thread
	private enum State {STOPPED, RUNNING, STARTING}

	/**
	 * The longest time {@link #stop()} waits for the sender to end, in milliseconds.
	 */
	static final long STOP_TIMEOUT = 10000;

    private State current_state = State.STOPPED;
	private State target_state = State.STOPPED;
	private final Object lifecycle = new Object();
	private Thread 	sendThread		= null;
	private String threadName;
	private Future<?> senderFuture;
	
	private ClientState clientState = null;
	private MqttOutputStream out;
	private ClientComms clientComms = null;
	private CommsTokenStore tokenStore = null;


	public CommsSender(ClientComms clientComms, ClientState clientState, CommsTokenStore tokenStore, OutputStream out) {
		this.out = new MqttOutputStream(clientState, out, clientComms.getClient().getClientId());
		this.clientComms = clientComms;
		this.clientState = clientState;
		this.tokenStore = tokenStore;
		log.setResourceName(clientComms.getClient().getClientId());
	}

	/**
	 * Starts up the Sender thread and waits until it runs, for at most the
	 * connection timeout of the client's connection options (no limit if it is 0
	 * or no connect has been requested), see
	 * {@link #start(String, ExecutorService, long)}.
	 * @param threadName the threadname
	 * @param executorService used to execute the thread
	 * @throws MqttException if the sender did not start, see
	 *             {@link #start(String, ExecutorService, long)}
	 */
	public void start(String threadName, ExecutorService executorService) throws MqttException {
		start(threadName, executorService, clientComms.getWorkerStartTimeout());
	}

	/**
	 * Starts up the Sender thread and waits until it runs.
	 * <p>
	 * The wait ends when the sender runs, when its task ends or is cancelled
	 * before it could run, when the start timeout expires or when the calling
	 * thread is interrupted. In every case but the first the sender is not
	 * running when this method returns and an exception is thrown.
	 *
	 * @param threadName the threadname
	 * @param executorService used to execute the thread
	 * @param startTimeout the longest time to wait for the sender to run, in
	 *            milliseconds; 0 waits without limit
	 * @throws MqttException if the task could not be submitted or ended before
	 *             it was seen running (reason
	 *             {@link MqttClientException#REASON_CODE_CONNECTION_LOST}), if the
	 *             start timeout expired (reason
	 *             {@link MqttClientException#REASON_CODE_CLIENT_TIMEOUT}) or if the
	 *             calling thread was interrupted (the cause is the
	 *             {@link InterruptedException}; the interrupt status is restored)
	 */
	public void start(String threadName, ExecutorService executorService, long startTimeout) throws MqttException {
		this.threadName = threadName;
		final String methodName = "start";
		long deadline = startTimeout > 0 ? System.nanoTime() + startTimeout * 1000000L : 0;
		synchronized (lifecycle) {
			if (current_state == State.STOPPED && target_state == State.STOPPED) {
				target_state = State.RUNNING;
				current_state = State.STARTING;
				senderFuture = null;
				try {
					if (executorService == null) {
						new Thread(this).start();
					} else {
						senderFuture = executorService.submit(this);
					}
				} catch (RuntimeException ex) {
					// For example a RejectedExecutionException from an executor that has been shut down
					current_state = State.STOPPED;
					target_state = State.STOPPED;
					lifecycle.notifyAll();
					// @TRACE 806=sender did not start
					log.fine(CLASS_NAME, methodName, "806", null, ex);
					throw new MqttException(MqttClientException.REASON_CODE_CONNECTION_LOST, ex);
				}
			}
			while (current_state == State.STARTING && target_state == State.RUNNING) {
				if (senderFuture != null && senderFuture.isDone()) {
					// Cancelled (or ended) before run() could mark the sender as running
					current_state = State.STOPPED;
					target_state = State.STOPPED;
					break;
				}
				long wait = 100;
				if (deadline != 0) {
					long left = (deadline - System.nanoTime()) / 1000000L;
					if (left <= 0) {
						abandonStart();
						// @TRACE 806=sender did not start
						log.fine(CLASS_NAME, methodName, "806");
						throw new MqttException(MqttClientException.REASON_CODE_CLIENT_TIMEOUT);
					}
					wait = Math.min(wait, left);
				}
				try {
					lifecycle.wait(wait);
				} catch (InterruptedException e) {
					abandonStart();
					Thread.currentThread().interrupt();
					// @TRACE 806=sender did not start
					log.fine(CLASS_NAME, methodName, "806", null, e);
					throw new MqttException(e);
				}
			}
			if (!isRunning()) {
				// @TRACE 806=sender did not start
				log.fine(CLASS_NAME, methodName, "806");
				throw new MqttException(MqttClientException.REASON_CODE_CONNECTION_LOST);
			}
		}
	}

	/**
	 * Gives up a start that has not run yet: the task is cancelled if possible,
	 * and if it runs after all it ends at once. Called holding the lifecycle lock.
	 */
	private void abandonStart() {
		target_state = State.STOPPED;
		if (senderFuture != null) {
			senderFuture.cancel(false);
			if (senderFuture.isDone() && current_state == State.STARTING) {
				current_state = State.STOPPED;
			}
		}
		lifecycle.notifyAll();
	}

	/**
	 * Stops the Sender's thread. This call blocks until the sender has ended, for
	 * at most {@link #STOP_TIMEOUT} milliseconds; it does not return while the
	 * sender is still writing. Called on the sender's own thread it does not wait;
	 * the sender ends when it returns to its loop. An interrupt does not end the
	 * wait early; the interrupt status is restored afterwards.
	 *
	 * @return true if the sender has ended (or is ending on the calling thread),
	 *         false if it was still running when the timeout expired
	 */
	public boolean stop() {
		final String methodName = "stop";
		synchronized (lifecycle) {
			if (current_state == State.STOPPED && target_state == State.STOPPED) {
				return true;
			}
			if (senderFuture != null && sendThread != Thread.currentThread()) {
				senderFuture.cancel(true);
			}
			//@TRACE 800=stopping sender
			log.fine(CLASS_NAME,methodName,"800");
			target_state = State.STOPPED;
			lifecycle.notifyAll();
		}
		clientState.notifyQueueLock();

		boolean stopped = false;
		boolean interrupted = false;
		long deadline = System.nanoTime() + STOP_TIMEOUT * 1000000L;
		while (true) {
			synchronized (lifecycle) {
				if (sendThread == Thread.currentThread()) {
					return true;
				}
				if (current_state == State.STOPPED) {
					stopped = true;
					break;
				}
				if (current_state == State.STARTING && senderFuture != null && senderFuture.isDone()) {
					// Cancelled before it ran
					current_state = State.STOPPED;
					stopped = true;
					break;
				}
				long left = (deadline - System.nanoTime()) / 1000000L;
				if (left <= 0) {
					break;
				}
				try {
					lifecycle.wait(Math.min(left, 100));
				} catch (InterruptedException e) {
					interrupted = true;
				}
			}
			// The sender may be waiting for work in ClientState.get()
			clientState.notifyQueueLock();
		}
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
		if (stopped) {
			//@TRACE 801=stopped
			log.fine(CLASS_NAME,methodName,"801");
		} else {
			// @TRACE 807=sender still running {0} ms after it was asked to stop
			log.warning(CLASS_NAME, methodName, "807", new Object[] { Long.valueOf(STOP_TIMEOUT) });
		}
		return stopped;
	}

	public void run() {
		Thread.currentThread().setName(threadName);
		final String methodName = "run";
		MqttWireMessage message = null;

		synchronized (lifecycle) {
			if (target_state != State.RUNNING) {
				// Stopped or abandoned before it could run
				current_state = State.STOPPED;
				lifecycle.notifyAll();
				return;
			}
			sendThread = Thread.currentThread();
			current_state = State.RUNNING;
			lifecycle.notifyAll();
		}

		try {
			State my_target;
			synchronized (lifecycle) {
				my_target = target_state;
			}
			while (my_target == State.RUNNING && (out != null)) {
				try {
					message = clientState.get();
					if (message != null) {
						//@TRACE 802=network send key={0} msg={1}
						log.fine(CLASS_NAME,methodName,"802", new Object[] {message.getKey(),message});

						if (message instanceof MqttAck) {
							out.write(message);
							out.flush();
						} else {
							MqttToken token = tokenStore.getToken(message);
							// While quiescing the tokenstore can be cleared so need
							// to check for null for the case where clear occurs
							// while trying to send a message.
							if (token != null) {
								synchronized (token) {
									out.write(message);
									try {
										out.flush();
									} catch (IOException ex) {
										// The flush has been seen to fail on disconnect of a SSL socket
										// as disconnect is in progress this should not be treated as an error
										if (!(message instanceof MqttDisconnect)) {
											throw ex;
										}
									}
									clientState.notifySent(message);
								}
							}
						}
					} else { // null message
						//@TRACE 803=get message returned null, stopping}
						log.fine(CLASS_NAME,methodName,"803");
						synchronized (lifecycle) {
							target_state = State.STOPPED;
						}
					}
				} catch (MqttException me) {
					handleRunException(message, me);
				} catch (Exception ex) {
					handleRunException(message, ex);
				}
				synchronized (lifecycle) {
					my_target = target_state;
				}
			} // end while
		} finally {
			synchronized (lifecycle) {
				current_state = State.STOPPED;
				sendThread = null;
				lifecycle.notifyAll();
			}
		}

		//@TRACE 805=<
		log.fine(CLASS_NAME, methodName,"805");

	}

	private void handleRunException(MqttWireMessage message, Exception ex) {
		final String methodName = "handleRunException";
		//@TRACE 804=exception
		log.severe(CLASS_NAME,methodName,"804",null, ex);
		MqttException mex;
		if ( !(ex instanceof MqttException)) {
			mex = new MqttException(MqttClientException.REASON_CODE_CONNECTION_LOST, ex);
		} else {
			mex = (MqttException)ex;
		}
		synchronized (lifecycle) {
			target_state = State.STOPPED;
		}
		clientComms.shutdownConnection(null, mex, null);
	}

	public boolean isRunning() {
		boolean result;
		synchronized (lifecycle) {
			result = (current_state == State.RUNNING && target_state == State.RUNNING);
		}
		return result;
	}
}
