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
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import org.eclipse.paho.mqttv5.client.MqttClientException;
import org.eclipse.paho.mqttv5.client.MqttToken;
import org.eclipse.paho.mqttv5.client.logging.Logger;
import org.eclipse.paho.mqttv5.client.logging.LoggerFactory;
import org.eclipse.paho.mqttv5.client.wire.MqttInputStream;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.packet.MqttAck;
import org.eclipse.paho.mqttv5.common.packet.MqttDisconnect;
import org.eclipse.paho.mqttv5.common.packet.MqttWireMessage;

/**
 * Receives MQTT packets from the server.
 */
public class CommsReceiver implements Runnable {
	private static final String CLASS_NAME = CommsReceiver.class.getName();
	private Logger log = LoggerFactory.getLogger(LoggerFactory.MQTT_CLIENT_MSG_CAT, CLASS_NAME);

	private enum State {STOPPED, RUNNING, STARTING, RECEIVING}

	/**
	 * The longest time {@link #stop()} waits for the receiver to end, in milliseconds.
	 */
	static final long STOP_TIMEOUT = 10000;

	private State current_state = State.STOPPED;
	private State target_state = State.STOPPED;
	private final Object lifecycle = new Object();
	private String threadName;
	private Future<?> receiverFuture;
	
	private ClientState clientState = null;
	private ClientComms clientComms = null;
	private MqttInputStream in;
	private CommsTokenStore tokenStore = null;
	private Thread recThread = null;

	public CommsReceiver(ClientComms clientComms, ClientState clientState, CommsTokenStore tokenStore, InputStream in) {
		this.in = new MqttInputStream(clientState, in, clientComms.getClient().getClientId());
		this.clientComms = clientComms;
		this.clientState = clientState;
		this.tokenStore = tokenStore;
		log.setResourceName(clientComms.getClient().getClientId());
	}

	/**
	 * Starts up the Receiver's thread and waits until it runs, for at most the
	 * connection timeout of the client's connection options (no limit if it is 0
	 * or no connect has been requested), see
	 * {@link #start(String, ExecutorService, long)}.
	 *
	 * @param threadName
	 *            the thread name.
	 * @param executorService
	 *            used to execute the thread
	 * @throws MqttException
	 *             if the receiver did not start, see
	 *             {@link #start(String, ExecutorService, long)}
	 */
	public void start(String threadName, ExecutorService executorService) throws MqttException {
		start(threadName, executorService, clientComms.getWorkerStartTimeout());
	}

	/**
	 * Starts up the Receiver's thread and waits until it runs.
	 * <p>
	 * The wait ends when the receiver runs, when its task ends or is cancelled
	 * before it could run (for example a peer that closed the connection before
	 * the receiver was seen running), when the start timeout expires or when the
	 * calling thread is interrupted. In every case but the first the receiver is
	 * not running when this method returns and an exception is thrown.
	 *
	 * @param threadName
	 *            the thread name.
	 * @param executorService
	 *            used to execute the thread
	 * @param startTimeout
	 *            the longest time to wait for the receiver to run, in
	 *            milliseconds; 0 waits without limit
	 * @throws MqttException
	 *             if the task could not be submitted or ended before it was seen
	 *             running (reason {@link MqttClientException#REASON_CODE_CONNECTION_LOST}),
	 *             if the start timeout expired (reason
	 *             {@link MqttClientException#REASON_CODE_CLIENT_TIMEOUT}) or if the
	 *             calling thread was interrupted (the cause is the
	 *             {@link InterruptedException}; the interrupt status is restored)
	 */
	public void start(String threadName, ExecutorService executorService, long startTimeout) throws MqttException {
		this.threadName = threadName;
		final String methodName = "start";
		// @TRACE 855=starting
		log.fine(CLASS_NAME, methodName, "855");
		long deadline = startTimeout > 0 ? System.nanoTime() + startTimeout * 1000000L : 0;
		synchronized (lifecycle) {
			if (current_state == State.STOPPED && target_state == State.STOPPED) {
				target_state = State.RUNNING;
				current_state = State.STARTING;
				receiverFuture = null;
				try {
					if (executorService == null) {
						new Thread(this).start();
					} else {
						receiverFuture = executorService.submit(this);
					}
				} catch (RuntimeException ex) {
					// For example a RejectedExecutionException from an executor that has been shut down
					current_state = State.STOPPED;
					target_state = State.STOPPED;
					lifecycle.notifyAll();
					// @TRACE 860=receiver did not start
					log.fine(CLASS_NAME, methodName, "860", null, ex);
					throw new MqttException(MqttClientException.REASON_CODE_CONNECTION_LOST, ex);
				}
			}
			while (current_state == State.STARTING && target_state == State.RUNNING) {
				if (receiverFuture != null && receiverFuture.isDone()) {
					// Cancelled (or ended) before run() could mark the receiver as running
					current_state = State.STOPPED;
					target_state = State.STOPPED;
					break;
				}
				long wait = 100;
				if (deadline != 0) {
					long left = (deadline - System.nanoTime()) / 1000000L;
					if (left <= 0) {
						abandonStart();
						// @TRACE 860=receiver did not start
						log.fine(CLASS_NAME, methodName, "860");
						throw new MqttException(MqttClientException.REASON_CODE_CLIENT_TIMEOUT);
					}
					wait = Math.min(wait, left);
				}
				try {
					lifecycle.wait(wait);
				} catch (InterruptedException e) {
					abandonStart();
					Thread.currentThread().interrupt();
					// @TRACE 860=receiver did not start
					log.fine(CLASS_NAME, methodName, "860", null, e);
					throw new MqttException(e);
				}
			}
			if (!isRunning()) {
				// The receiver ended (or was stopped) before it was seen running, for example
				// because the peer closed the connection at once.
				// @TRACE 860=receiver did not start
				log.fine(CLASS_NAME, methodName, "860");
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
		if (receiverFuture != null) {
			receiverFuture.cancel(false);
			if (receiverFuture.isDone() && current_state == State.STARTING) {
				current_state = State.STOPPED;
			}
		}
		lifecycle.notifyAll();
	}

	/**
	 * Stops the Receiver's thread. This call blocks until the receiver has ended,
	 * for at most {@link #STOP_TIMEOUT} milliseconds. Called on the receiver's own
	 * thread it does not wait; the receiver ends when it returns to its loop.
	 *
	 * @return true if the receiver has ended (or is ending on the calling thread),
	 *         false if it was still running when the timeout expired
	 */
	public boolean stop() {
		requestStop();
		return awaitStop(STOP_TIMEOUT);
	}

	/**
	 * Asks the receiver to stop and returns at once. The receiver ends when its
	 * current read returns, for example because the network connection was closed.
	 * Use {@link #awaitStop(long)} to wait for it.
	 */
	void requestStop() {
		final String methodName = "stop";
		synchronized (lifecycle) {
			if (receiverFuture != null && recThread != Thread.currentThread()) {
				receiverFuture.cancel(true);
			}
			//@TRACE 850=stopping
			log.fine(CLASS_NAME,methodName, "850");
			target_state = State.STOPPED;
			lifecycle.notifyAll();
		}
	}

	/**
	 * Waits until the receiver has ended. Called on the receiver's own thread it
	 * returns at once. An interrupt does not end the wait early; the interrupt status
	 * is restored afterwards.
	 *
	 * @param timeout
	 *            the longest time to wait, in milliseconds
	 * @return true if the receiver has ended (or is ending on the calling thread),
	 *         false if it was still running when the timeout expired
	 */
	boolean awaitStop(long timeout) {
		final String methodName = "stop";
		boolean stopped = false;
		boolean interrupted = false;
		long deadline = System.nanoTime() + timeout * 1000000L;
		synchronized (lifecycle) {
			if (recThread == Thread.currentThread()) {
				return true;
			}
			while (true) {
				if (current_state == State.STOPPED) {
					stopped = true;
					break;
				}
				if (current_state == State.STARTING && receiverFuture != null && receiverFuture.isDone()) {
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
					lifecycle.wait(left);
				} catch (InterruptedException e) {
					interrupted = true;
				}
			}
		}
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
		if (stopped) {
			//@TRACE 851=stopped
			log.fine(CLASS_NAME,methodName,"851");
		} else {
			// @TRACE 861=receiver still running {0} ms after it was asked to stop
			log.warning(CLASS_NAME, methodName, "861", new Object[] { Long.valueOf(timeout) });
		}
		return stopped;
	}

	/**
	 * Run loop to receive messages from the server.
	 */
	public void run() {
		Thread.currentThread().setName(threadName);
		final String methodName = "run";
		MqttToken token = null;

		synchronized (lifecycle) {
			if (target_state != State.RUNNING) {
				// Stopped or abandoned before it could run
				current_state = State.STOPPED;
				lifecycle.notifyAll();
				return;
			}
			recThread = Thread.currentThread();
			current_state = State.RUNNING;
			lifecycle.notifyAll();
		}

		try {
			State my_target;
			synchronized (lifecycle) {
				my_target = target_state;
			}
			while (my_target == State.RUNNING && (in != null)) {
				try {
					//@TRACE 852=network read message
					log.fine(CLASS_NAME,methodName,"852");
					if (in.available() > 0) {
						synchronized (lifecycle) {
							current_state = State.RECEIVING;
						}
					}
					MqttWireMessage message = in.readMqttWireMessage();
					synchronized (lifecycle) {
						current_state = State.RUNNING;
					}

					// instanceof checks if message is null
					if (message instanceof MqttAck) {
						token = tokenStore.getToken(message);
						if (token != null) {
							synchronized (token) {
								// Ensure the notify processing is done under a lock on the token
								// This ensures that the send processing can complete before the
								// receive processing starts! ( request and ack and ack processing
								// can occur before request processing is complete if not!
								clientState.notifyReceivedAck((MqttAck) message);
							}
						} else {
							// This is an ack for a message we no longer have a ticket for.
							log.fine(CLASS_NAME, methodName, "857");
							clientState.handleOrphanedAcks((MqttAck) message);
						} 
					} else if (message != null && message instanceof MqttDisconnect) {
						// This is a Disconnect Message
						clientComms.shutdownConnection(null, new MqttException(MqttClientException.REASON_CODE_SERVER_DISCONNECTED, (MqttDisconnect) message), (MqttDisconnect) message);
					} else {
						if (message != null) {
							// A new message has arrived
							clientState.notifyReceivedMsg(message);
						}
                                                else {
                                                    if (!clientComms.isConnected() && !clientComms.isConnecting()) {
                                                         throw new IOException("Connection is lost.");
                                                    }
                                                }
					}
				} 
				catch (MqttException ex) {
					// @TRACE 856=Stopping, MQttException
					log.fine(CLASS_NAME, methodName, "856", null, ex);
					synchronized (lifecycle) {
						target_state = State.STOPPED;
					}
					// Token maybe null but that is handled in shutdown
					clientComms.shutdownConnection(token, ex, null);
				} 
				catch (IOException ioe) {
					// @TRACE 853=Stopping due to IOException
					log.fine(CLASS_NAME, methodName, "853");
                                        if (target_state != State.STOPPED) {
					    synchronized (lifecycle) {
						target_state = State.STOPPED;
					    }
					    // An EOFException could be raised if the broker processes the
					    // DISCONNECT and ends the socket before we complete. As such,
					    // only shutdown the connection if we're not already shutting down.
					    if (!clientComms.isDisconnecting()) {
						clientComms.shutdownConnection(token,
							new MqttException(MqttClientException.REASON_CODE_CONNECTION_LOST, ioe), null);
					    }
                                        }
				}
				finally {
					synchronized (lifecycle) {
						current_state = State.RUNNING;
					}
				}
				synchronized (lifecycle) {
					my_target = target_state;
				}
			} // end while
		} finally {
			synchronized (lifecycle) {
				current_state = State.STOPPED;
				recThread = null;
				lifecycle.notifyAll();
			}
		} // end try

		//@TRACE 854=<
		log.fine(CLASS_NAME,methodName,"854");
	}

	public boolean isRunning() {
		boolean result;
		synchronized (lifecycle) {
			result = ((current_state == State.RUNNING || current_state == State.RECEIVING)
					&& target_state == State.RUNNING);
		}
		return result;
	}

	/**
	 * Returns the receiving state.
	 *
	 * @return true if the receiver is receiving data, false otherwise.
	 */
	public boolean isReceiving() {
		boolean result;
		synchronized (lifecycle) {
			result = (current_state == State.RECEIVING);
		}
		return result;
	}
}
