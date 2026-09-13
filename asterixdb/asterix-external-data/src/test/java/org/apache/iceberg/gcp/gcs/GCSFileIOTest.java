/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.iceberg.gcp.gcs;

import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import org.apache.asterix.external.util.ExternalDataConstants;
import org.apache.asterix.external.util.google.GCSConstants;
import org.apache.asterix.external.util.iceberg.IcebergUtils;
import org.apache.hyracks.util.annotations.AiProvenance;
import org.apache.hyracks.util.annotations.AiProvenance.Agent;
import org.apache.hyracks.util.annotations.AiProvenance.ContributionKind;
import org.apache.hyracks.util.annotations.AiProvenance.Tool;
import org.apache.iceberg.io.EagerInputFile;
import org.apache.iceberg.io.InputFile;
import org.apache.iceberg.io.SeekableInputStream;
import org.junit.Assert;
import org.junit.Test;

import com.google.auth.Credentials;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.cloud.NoCredentials;
import com.google.cloud.ReadChannel;
import com.google.cloud.RestorableState;
import com.google.cloud.storage.Storage;

@AiProvenance(agent = Agent.CLAUDE_OPUS_5_5, tool = Tool.CLAUDE_CODE_UI, contributionKind = ContributionKind.TEST_GENERATED, notes = "MB-76230: GCS reads use the collection's credentials and read small files through EagerInputFile")
public class GCSFileIOTest {

    private static final String CATALOG_ACCOUNT = "catalog@project.iam.gserviceaccount.com";
    private static final String COLLECTION_ACCOUNT = "collection@project.iam.gserviceaccount.com";

    @Test
    public void storageUsesCollectionCredentialsNotCatalogCredentials() throws Exception {
        Map<String, String> collection = new HashMap<>();
        collection.put(GCSConstants.JSON_CREDENTIALS_FIELD_NAME, serviceAccountJson(COLLECTION_ACCOUNT));
        Credentials credentials = storageCredentials(collection);
        Assert.assertTrue(credentials instanceof ServiceAccountCredentials);
        Assert.assertEquals(COLLECTION_ACCOUNT, ((ServiceAccountCredentials) credentials).getClientEmail());
    }

    @Test
    public void storageIgnoresCatalogCredentialsWhenCollectionHasNone() throws Exception {
        Assert.assertSame(NoCredentials.getInstance(), storageCredentials(new HashMap<>()));
    }

    @Test
    public void eagerInputFileReadsWholeFile() throws Exception {
        // Iceberg's Parquet reader wraps files of 1 MiB or less in an EagerInputFile, which reads the whole file and
        // then expects read() to return -1
        byte[] data = new byte[24931];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i * 31 + 7);
        }
        Storage storage = inMemoryStorage(data);
        try (GCSFileIO io = new GCSFileIO(() -> storage)) {
            io.initialize(new HashMap<>());
            InputFile file = io.newInputFile("gs://bucket/data/00000.parquet", data.length);
            try (SeekableInputStream in = EagerInputFile.of(file, data.length).newStream()) {
                byte[] buffer = new byte[data.length];
                Assert.assertEquals(data.length, in.read(buffer, 0, buffer.length));
                Assert.assertArrayEquals(data, buffer);
                Assert.assertEquals(-1, in.read());
            }
        }
    }

    /**
     * Builds the reader's properties the way an Iceberg scan does, with the catalog link's service account on the
     * catalog side, and returns the credentials the resulting GCS client authenticates with
     */
    private static Credentials storageCredentials(Map<String, String> collectionAuth) throws Exception {
        Map<String, String> catalog = new HashMap<>();
        catalog.put(GCSConstants.JSON_CREDENTIALS_FIELD_NAME, serviceAccountJson(CATALOG_ACCOUNT));
        Map<String, String> configuration = new HashMap<>(collectionAuth);
        configuration.put(ExternalDataConstants.KEY_EXTERNAL_SOURCE_TYPE, ExternalDataConstants.KEY_ADAPTER_NAME_GCS);
        IcebergUtils.putCatalogProperties(configuration, catalog);
        Map<String, String> readerProperties = IcebergUtils.filterCatalogProperties(configuration);
        try (PrefixedStorage storage = new PrefixedStorage("gs", readerProperties, null)) {
            return storage.storage().getOptions().getCredentials();
        }
    }

    private static String serviceAccountJson(String email) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String key = Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
        String pem = "-----BEGIN PRIVATE KEY-----\\n" + key + "\\n-----END PRIVATE KEY-----\\n";
        return "{\"type\": \"service_account\", \"project_id\": \"project\", \"private_key_id\": \"id\","
                + " \"private_key\": \"" + pem + "\", \"client_email\": \"" + email + "\", \"client_id\": \"1\","
                + " \"token_uri\": \"https://oauth2.googleapis.com/token\"}";
    }

    private static Storage inMemoryStorage(byte[] data) {
        return (Storage) Proxy.newProxyInstance(Storage.class.getClassLoader(), new Class<?>[] { Storage.class },
                (proxy, method, args) -> {
                    if ("reader".equals(method.getName())) {
                        return new InMemoryReadChannel(data);
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static class InMemoryReadChannel implements ReadChannel {
        private final byte[] data;
        private int position;
        private boolean open = true;

        InMemoryReadChannel(byte[] data) {
            this.data = data;
        }

        @Override
        public int read(ByteBuffer dst) {
            if (position >= data.length) {
                return -1;
            }
            int n = Math.min(dst.remaining(), data.length - position);
            dst.put(data, position, n);
            position += n;
            return n;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }

        @Override
        public void seek(long newPosition) {
            position = (int) newPosition;
        }

        @Override
        public void setChunkSize(int chunkSize) {
        }

        @Override
        public RestorableState<ReadChannel> capture() {
            throw new UnsupportedOperationException();
        }
    }
}
