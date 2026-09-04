/*******************************************************************************
 * Copyright (c) 2026 IBM Corp and others.
 *
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * and Eclipse Distribution License v1.0 which accompany this distribution.
 *
 * The Eclipse Public License is available at
 *    https://www.eclipse.org/legal/epl-2.0
 * and the Eclipse Distribution License is available at
 *   https://www.eclipse.org/org/documents/edl-v10.php
 */
package org.eclipse.paho.client.mqttv3.test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.internal.wire.MqttPublish;
import org.eclipse.paho.client.mqttv3.internal.wire.MqttWireMessage;
import org.junit.Assert;
import org.junit.Test;

/**
 * Decoding of inbound PUBLISH packets, in particular the malformed ones a
 * broker must never send but that the client has to survive.
 *
 * Reproducer for issue #394: a PUBLISH whose fixed-header QoS bits are both
 * set used to surface as an {@link IllegalArgumentException} from
 * {@code MqttMessage.validateQos()}, which escaped the receiver thread.
 */
public class MqttPublishDecodeTest {

	private static final String TOPIC = "a/b";
	private static final byte[] PAYLOAD = "hello".getBytes();
	private static final int MSG_ID = 0x1234;

	/**
	 * Builds a complete PUBLISH packet with the given fixed-header flag nibble
	 * (bit 3 dup, bits 2-1 QoS, bit 0 retain).
	 */
	private static byte[] publishPacket(int flags) throws IOException {
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		byte[] topic = TOPIC.getBytes("UTF-8");
		body.write(topic.length >> 8);
		body.write(topic.length & 0xFF);
		body.write(topic);
		if (((flags >> 1) & 0x03) > 0) {
			body.write(MSG_ID >> 8);
			body.write(MSG_ID & 0xFF);
		}
		body.write(PAYLOAD);

		ByteArrayOutputStream packet = new ByteArrayOutputStream();
		packet.write((MqttWireMessage.MESSAGE_TYPE_PUBLISH << 4) | (flags & 0x0F));
		packet.write(MqttWireMessage.encodeMBI(body.size()));
		packet.write(body.toByteArray());
		return packet.toByteArray();
	}

	@Test
	public void validQosLevelsDecode() throws Exception {
		for (int qos = 0; qos <= 2; qos++) {
			MqttWireMessage decoded = MqttWireMessage.createWireMessage(publishPacket(qos << 1));
			Assert.assertTrue("QoS " + qos + " should decode to a PUBLISH", decoded instanceof MqttPublish);
			MqttPublish publish = (MqttPublish) decoded;
			Assert.assertEquals(TOPIC, publish.getTopicName());
			Assert.assertEquals(qos, publish.getMessage().getQos());
			Assert.assertArrayEquals(PAYLOAD, publish.getMessage().getPayload());
			if (qos > 0) {
				Assert.assertEquals(MSG_ID, publish.getMessageId());
			}
		}
	}

	@Test
	public void bothQosBitsSetIsReportedAsInvalidMessage() throws Exception {
		// QoS bits 11 with every combination of the dup and retain flags.
		int[] malformedFlags = { 0x06, 0x07, 0x0E, 0x0F };
		for (int flags : malformedFlags) {
			byte[] packet = publishPacket(flags);
			try {
				MqttWireMessage.createWireMessage(packet);
				Assert.fail("flags 0x" + Integer.toHexString(flags) + ": a PUBLISH with QoS 3 must be rejected");
			} catch (MqttException expected) {
				Assert.assertEquals("flags 0x" + Integer.toHexString(flags),
						MqttException.REASON_CODE_INVALID_MESSAGE, expected.getReasonCode());
			} catch (RuntimeException unexpected) {
				// This is the failure mode from issue #394: an unchecked exception
				// that nothing on the receive path catches.
				Assert.fail("flags 0x" + Integer.toHexString(flags) + ": expected an MqttException, got "
						+ unexpected);
			}
		}
	}
}
