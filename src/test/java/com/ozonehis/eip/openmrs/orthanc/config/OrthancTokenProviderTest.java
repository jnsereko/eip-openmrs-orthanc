/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import okhttp3.Request;
import org.junit.jupiter.api.Test;

/** The token header is added only when there is a token (UVL-EMR#1044). */
class OrthancTokenProviderTest {

    @Test
    void shouldAddTheTokenHeaderWhenThereIsAToken() {
        Request request = OrthancTokenProvider.withToken(new Request.Builder().url("http://orthanc:8042/studies"), "a-token")
                .build();

        assertEquals("a-token", request.header("token"));
    }

    @Test
    void shouldSendNoTokenHeaderWhenOrthancTokenAuthIsOff() {
        OrthancTokenProvider provider = new OrthancTokenProvider();

        Request request = OrthancTokenProvider.withToken(
                        new Request.Builder().url("http://orthanc:8042/studies"), provider.getToken())
                .build();

        assertNull(request.header("token"));
    }
}
