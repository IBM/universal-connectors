/*
 * Copyright © 2025 Software GmbH, Darmstadt, Germany and/or its licensors
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 *
 */

package com.softwareag.adabas.auditing.logstash;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.softwareag.entirex.aci.Broker;
import com.softwareag.entirex.aci.BrokerException;
import com.softwareag.entirex.aci.BrokerMessage;
import com.softwareag.entirex.aci.BrokerService;
import com.softwareag.entirex.aci.UnitofWork;

/**
 * {@link BrokerConnection} to an EntireX Broker service with the EntireX ACI for Java, receiving in
 * units of work. The service is registered as a server of {@code class/server/service}; a receive
 * that gets no message within the wait time returns {@code null}, and the receive length is adjusted
 * by Broker to a longer message.
 */
final class EntireXConnection implements BrokerConnection {

    private static final Logger logger = LogManager.getLogger(EntireXConnection.class);

    /** Error class and code of a receive that got no message within the wait time. */
    private static final int TIMEOUT = 74;

    private final String brokerId;
    private final String user;
    private final String token;
    private final String serviceName;
    private final String waitTime;
    private final int receiveLength;

    private Broker broker;
    private BrokerService service;
    private UnitofWork uow;

    /**
     * @param host          host name or IP address of the Broker
     * @param port          port of the Broker
     * @param user          user ID for the logon
     * @param token         token of the user
     * @param serviceName   class/server/service
     * @param waitTime      wait time of a receive in Broker notation, e.g. {@code 30s}
     * @param receiveLength receive buffer length in bytes
     */
    EntireXConnection(final String host, final int port, final String user, final String token,
            final String serviceName, final String waitTime, final int receiveLength) {
        this.brokerId = host + ":" + port;
        this.user = user;
        this.token = token;
        this.serviceName = serviceName;
        this.waitTime = waitTime;
        this.receiveLength = receiveLength;
    }

    @Override
    public String name() {
        return brokerId + " " + serviceName;
    }

    @Override
    public synchronized void open() throws BrokerException {
        broker = new Broker(brokerId, user, token, Integer.MAX_VALUE);
        service = new BrokerService(broker, serviceName);
        service.register();
        service.setDefaultWaittime(waitTime);
        service.setMaxReceiveLen(receiveLength);
        service.setAdjustReceiveLen(true);
        broker.logon();
    }

    @Override
    public byte[] receive() throws BrokerException {
        final UnitofWork unit;
        synchronized (this) {
            if (service == null) {
                throw new IllegalStateException("Broker service " + name() + " is not open");
            }
            if (uow == null) {
                uow = new UnitofWork(service);
            }
            unit = uow;
        }
        try {
            final BrokerMessage message = unit.receive(); // blocks up to the wait time, so not synchronized
            return message != null ? message.getMessage() : null;
        } catch (BrokerException e) {
            if (e.getErrorClass() == TIMEOUT && e.getErrorCode() == TIMEOUT) {
                return null;
            }
            throw e;
        }
    }

    /**
     * Commits when the unit of work is received completely; a unit of several messages ends with its last.
     * The unit is kept if the commit fails, so that {@link #backout()} can give it back to Broker.
     */
    @Override
    public synchronized boolean commit() throws BrokerException {
        if (uow == null) {
            return false; // closed or given back meanwhile: nothing is committed
        }
        if ("RECV_ONLY".equals(uow.getStatus()) || "RECV_LAST".equals(uow.getStatus())) {
            uow.commitEndConversation();
            uow = null;
            return true;
        }
        return false;
    }

    @Override
    public synchronized void backout() throws BrokerException {
        if (uow != null) {
            final UnitofWork unit = uow;
            uow = null;
            unit.backout();
        }
    }

    /** Every step is tried, even if one before fails. */
    @Override
    public synchronized void close() {
        uow = null;
        if (service != null) {
            try {
                service.deregisterImmediate();
            } catch (Exception e) {
                logger.warn("Broker service {} cannot be deregistered: {}", serviceName, e.toString());
            }
            service = null;
        }
        if (broker != null) {
            try {
                broker.logoff();
            } catch (Exception e) {
                logger.warn("Logoff from Broker {} failed: {}", brokerId, e.toString());
            }
            try {
                broker.disconnect();
            } catch (Exception e) {
                logger.warn("Disconnect from Broker {} failed: {}", brokerId, e.toString());
            }
            broker = null;
        }
    }
}
