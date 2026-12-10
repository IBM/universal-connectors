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

/**
 * The connection to the Broker service from which the input receives the messages of AUD. The input
 * decides when to retry; an implementation only reports its errors.
 */
interface BrokerConnection {

    /** A name of the service for the log. */
    String name();

    /** Registers the service and logs on. */
    void open() throws Exception;

    /** Returns the next message, or {@code null} if none came within the wait time. */
    byte[] receive() throws Exception;

    /**
     * Confirms the messages received, so that Broker does not send them again, if the unit of work is
     * received completely.
     *
     * @return {@code true} if the unit is committed, {@code false} if more of its messages follow
     */
    boolean commit() throws Exception;

    /** Gives the messages received since the last commit back to Broker, which sends them again. */
    void backout() throws Exception;

    /** Deregisters the service and logs off. Logs its errors; may be called more than once. */
    void close();
}
