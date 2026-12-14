/*-
 * ╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲
 * SNMP Java Client
 * ჻჻჻჻჻჻
 * Copyright 2023 MetricsHub
 * ჻჻჻჻჻჻
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Lesser Public License for more details.
 *
 * You should have received a copy of the GNU General Lesser Public
 * License along with this program.  If not, see
 * <http://www.gnu.org/licenses/lgpl-3.0.html>.
 * ╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱
 */

package org.metricshub.snmp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import uk.co.westhawk.snmp.stack.PduException;

/**
 * A fake SNMPv3 agent on loopback answers the engine ID discovery with a
 * usmStatsUnknownEngineIDs Report, then answers the GETNEXT with either a
 * Report or a Response.
 */
class SnmpClientReportTest {

	private static final String USER = "unknownUser";
	private static final byte[] ENGINE_ID = { (byte) 0x80, 0x00, 0x1f, (byte) 0x88, 0x04, 't', 'e', 's', 't' };
	private static final String USM_STATS_UNKNOWN_ENGINE_IDS = "1.3.6.1.6.3.15.1.1.4.0";
	private static final String USM_STATS_UNKNOWN_USER_NAMES = "1.3.6.1.6.3.15.1.1.3.0";
	private static final String SYS_DESCR = "1.3.6.1.2.1.1.1.0";
	private static final int REPORT = 0xA8;
	private static final int RESPONSE = 0xA2;
	private static final int OCTET_STRING = 0x04;
	private static final int COUNTER32 = 0x41;

	private DatagramSocket agent;
	private SnmpClient client;

	@AfterEach
	void tearDown() {
		if (client != null) {
			client.freeResources();
		}
		if (agent != null) {
			agent.close();
		}
	}

	@Test
	void testReportIsNotAValue() throws Exception {
		startAgent(REPORT, varbind(USM_STATS_UNKNOWN_USER_NAMES, COUNTER32, new byte[] { 2 }));

		final PduException e = assertThrows(PduException.class, () -> client.getNext("1.3.6.1"));
		assertTrue(e.getMessage().contains("usmStatsUnknownUserNames"), e.getMessage());
	}

	@Test
	void testResponseIsStillAValue() throws Exception {
		startAgent(RESPONSE, varbind(SYS_DESCR, OCTET_STRING, "fake agent".getBytes(StandardCharsets.US_ASCII)));

		assertEquals(SYS_DESCR + "\tASN_OCTET_STR\tfake agent", client.getNext("1.3.6.1"));
	}

	/**
	 * Starts the fake agent and the noAuthNoPriv SNMPv3 client that queries it. The long retry interval only
	 * bounds a failure: snmp-java's transmitter threads run at the minimum priority and can wait seconds on a busy
	 * machine.
	 *
	 * @param pduType The type of the PDU answering the GETNEXT.
	 * @param varbind The varbind of that PDU.
	 */
	private void startAgent(final int pduType, final byte[] varbind) throws Exception {

		agent = new DatagramSocket(0, InetAddress.getLoopbackAddress());
		final Thread thread = new Thread(() -> serve(pduType, varbind), "fake-snmpv3-agent");
		thread.setDaemon(true);
		thread.start();
		client = new SnmpClient("127.0.0.1", agent.getLocalPort(), SnmpClient.SNMP_V3, new int[] { 10000 }, null,
				null, USER, null, null, null, null, null);
	}

	/**
	 * Answers the discovery (empty engine ID) with a usmStatsUnknownEngineIDs
	 * Report, and any other request with the given PDU.
	 */
	private void serve(final int pduType, final byte[] varbind) {
		final byte[] buffer = new byte[65535];
		try {
			while (true) {
				final DatagramPacket request = new DatagramPacket(buffer, buffer.length);
				agent.receive(request);
				final List<byte[]> message = children(children(Arrays.copyOf(buffer, request.getLength())).get(0));
				final int msgId = integer(children(message.get(1)).get(0));
				final List<byte[]> usm = children(children(message.get(2)).get(0));
				final boolean discovery = usm.get(0).length == 0;
				final List<byte[]> scopedPdu = children(message.get(3));
				final int requestId = integer(children(scopedPdu.get(2)).get(0));
				final byte[] answer = discovery
						? message(msgId, "", REPORT, requestId,
								varbind(USM_STATS_UNKNOWN_ENGINE_IDS, COUNTER32, new byte[] { 1 }))
						: message(msgId, new String(usm.get(3), StandardCharsets.US_ASCII), pduType, requestId,
								varbind);
				agent.send(new DatagramPacket(answer, answer.length, request.getSocketAddress()));
			}
		} catch (SocketException closed) {
			// the test is over
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * Encodes an SNMPv3 noAuthNoPriv message sent by the agent's engine.
	 */
	private static byte[] message(final int msgId, final String user, final int pduType, final int requestId,
			final byte[] varbind) {
		final byte[] header = tlv(0x30, integer(msgId), integer(65507), tlv(OCTET_STRING, new byte[] { 0 }),
				integer(3));
		final byte[] usm = tlv(0x30, tlv(OCTET_STRING, ENGINE_ID), integer(1), integer(100),
				tlv(OCTET_STRING, user.getBytes(StandardCharsets.US_ASCII)), tlv(OCTET_STRING), tlv(OCTET_STRING));
		final byte[] pdu = tlv(pduType, integer(requestId), integer(0), integer(0), tlv(0x30, varbind));
		final byte[] scopedPdu = tlv(0x30, tlv(OCTET_STRING, ENGINE_ID), tlv(OCTET_STRING), pdu);
		return tlv(0x30, integer(3), header, tlv(OCTET_STRING, usm), scopedPdu);
	}

	private static byte[] varbind(final String oid, final int valueType, final byte[] value) {
		final String[] ids = oid.split("\\.");
		final ByteArrayOutputStream encodedOid = new ByteArrayOutputStream();
		encodedOid.write(40 * Integer.parseInt(ids[0]) + Integer.parseInt(ids[1]));
		for (int i = 2; i < ids.length; i++) {
			// every sub-identifier of the OIDs above is below 128: one byte each
			encodedOid.write(Integer.parseInt(ids[i]));
		}
		return tlv(0x30, tlv(0x06, encodedOid.toByteArray()), tlv(valueType, value));
	}

	private static byte[] integer(final int value) {
		return tlv(0x02, BigInteger.valueOf(value).toByteArray());
	}

	private static int integer(final byte[] content) {
		return new BigInteger(content).intValue();
	}

	private static byte[] tlv(final int tag, final byte[]... contents) {
		final ByteArrayOutputStream content = new ByteArrayOutputStream();
		for (byte[] part : contents) {
			content.write(part, 0, part.length);
		}
		final ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.write(tag);
		final int length = content.size();
		if (length < 0x80) {
			out.write(length);
		} else {
			out.write(0x82);
			out.write(length >> 8);
			out.write(length);
		}
		out.write(content.toByteArray(), 0, length);
		return out.toByteArray();
	}

	/**
	 * Decodes consecutive TLVs.
	 *
	 * @param content The content of a constructed TLV or of an OCTET STRING.
	 * @return The contents of the TLVs (tag and length removed).
	 */
	private static List<byte[]> children(final byte[] content) {
		final List<byte[]> result = new ArrayList<>();
		final int[] position = { 0 };
		while (position[0] < content.length) {
			result.add(value(content, position));
		}
		return result;
	}

	private static byte[] value(final byte[] buffer, final int[] position) {
		int index = position[0] + 1;
		int length = buffer[index++] & 0xFF;
		if (length >= 0x80) {
			final int bytes = length & 0x7F;
			length = 0;
			for (int i = 0; i < bytes; i++) {
				length = (length << 8) | (buffer[index++] & 0xFF);
			}
		}
		position[0] = index + length;
		return Arrays.copyOfRange(buffer, index, index + length);
	}
}
