/*
 *  Copyright 2022 Cojen.org
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.cojen.dirmi.core;

import java.io.IOException;

import java.util.function.Function;

import javax.net.SocketFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import org.cojen.dirmi.Connector;
import org.cojen.dirmi.Session;

/**
 * 
 *
 * @author Brian S O'Neill
 */
public final class SecureConnector implements Connector {
    public static final SecureConnector THE = new SecureConnector(null, null);

    private final SSLContext mContext;
    private final Function<SSLParameters, SSLParameters> mParamsSetter;

    public SecureConnector(SSLContext context,
                           Function<SSLParameters, SSLParameters> paramsSetter) {
        mContext = context;
        mParamsSetter = paramsSetter;
    }

    @Override
    public void connect(Session session) throws IOException {
        SocketFactory factory;
        if (mContext == null) {
            factory = SSLSocketFactory.getDefault();
        } else {
            factory = mContext.getSocketFactory();
        }

        var s = (SSLSocket) factory.createSocket();

        SSLParameters params = s.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");

        if (mParamsSetter != null) {
            params = mParamsSetter.apply(params);
        }

        s.setSSLParameters(params);

        s.connect(session.remoteAddress());
        session.connected(s);
    }
}
