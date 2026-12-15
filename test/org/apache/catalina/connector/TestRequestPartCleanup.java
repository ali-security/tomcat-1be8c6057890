/*
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.apache.catalina.connector;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.MultipartConfigElement;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.Part;

import org.junit.Assert;
import org.junit.Test;

import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.startup.TomcatBaseTest;
import org.apache.tomcat.util.buf.ByteChunk;

/**
 * Tests that the temporary files created for uploaded parts are removed as soon as multi-part processing fails rather
 * than being left in the upload location until the associated objects are garbage collected.
 */
public class TestRequestPartCleanup extends TomcatBaseTest {

    private static final String CRLF = "\r\n";
    private static final String BOUNDARY = "partCleanupBoundary";
    private static final int MAX_POST_SIZE = 100;
    private static final int VALUE_SIZE = 2 * MAX_POST_SIZE;


    /*
     * Control test. Confirms that, with a file size threshold of zero, the parts really are written to the upload
     * location so the failure tests below are not passing vacuously.
     */
    @Test
    public void testSuccessfulUploadWritesParts() throws Exception {
        File location = createUploadLocation();

        String body = filePart() + formField("small", "value") + endOfBody();
        String result = doRequest(location, body);

        String prefix = "PARTS-2-";
        Assert.assertTrue(result, result.startsWith(prefix));
        int tempFileCount = Integer.parseInt(result.substring(prefix.length()));
        Assert.assertTrue(result, tempFileCount > 0);
    }


    @Test
    public void testFilePartThenOversizedFormField() throws Exception {
        File location = createUploadLocation();

        String body = filePart() + formField("big", oversizedValue()) + endOfBody();

        // No temporary files may remain once getParts() has failed
        Assert.assertEquals("ISE-0", doRequest(location, body));
        Assert.assertEquals(0, countTempFiles(location));
    }


    @Test
    public void testOversizedFormFieldThenFilePart() throws Exception {
        File location = createUploadLocation();

        /*
         * The file part is never added to the parts for the request so, without explicit clean-up, nothing other than
         * GC would ever remove the temporary file created for it.
         */
        String body = formField("big", oversizedValue()) + filePart() + endOfBody();

        // No temporary files may remain once getParts() has failed
        Assert.assertEquals("ISE-0", doRequest(location, body));
        Assert.assertEquals(0, countTempFiles(location));
    }


    private File createUploadLocation() throws IOException {
        File location = Files.createTempDirectory(getTemporaryDirectory().toPath(), "upload").toFile();
        addDeleteOnTearDown(location);
        return location;
    }


    private String doRequest(File location, String body) throws Exception {
        Tomcat tomcat = getTomcatInstance();
        // Limits the size of the non-file parts
        tomcat.getConnector().setMaxPostSize(MAX_POST_SIZE);

        Context ctx = getProgrammaticRootContext();
        Wrapper w = Tomcat.addServlet(ctx, "upload", new PartCleanupServlet(location));
        // File size threshold of zero so every part is written to the upload location
        w.setMultipartConfigElement(new MultipartConfigElement(location.getAbsolutePath(), -1, -1, 0));
        ctx.addServletMappingDecoded("/upload", "upload");

        tomcat.start();

        Map<String,List<String>> reqHeaders = new HashMap<>();
        reqHeaders.put("Content-Type", Arrays.asList("multipart/form-data; boundary=" + BOUNDARY));

        ByteChunk out = new ByteChunk();
        int rc = postUrl(body.getBytes(StandardCharsets.ISO_8859_1), "http://localhost:" + getPort() + "/upload", out,
                reqHeaders, null);

        Assert.assertEquals(HttpServletResponse.SC_OK, rc);
        return out.toString();
    }


    private static String filePart() {
        StringBuilder sb = new StringBuilder();
        sb.append("--").append(BOUNDARY).append(CRLF);
        sb.append("Content-Disposition: form-data; name=\"file\"; filename=\"test.txt\"").append(CRLF);
        sb.append("Content-Type: application/octet-stream").append(CRLF);
        sb.append(CRLF);
        for (int i = 0; i < VALUE_SIZE; i++) {
            sb.append('f');
        }
        sb.append(CRLF);
        return sb.toString();
    }


    private static String formField(String name, String value) {
        StringBuilder sb = new StringBuilder();
        sb.append("--").append(BOUNDARY).append(CRLF);
        sb.append("Content-Disposition: form-data; name=\"").append(name).append('"').append(CRLF);
        sb.append(CRLF);
        sb.append(value);
        sb.append(CRLF);
        return sb.toString();
    }


    private static String oversizedValue() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < VALUE_SIZE; i++) {
            sb.append('v');
        }
        return sb.toString();
    }


    private static String endOfBody() {
        return "--" + BOUNDARY + "--" + CRLF;
    }


    private static int countTempFiles(File location) {
        File[] files = location.listFiles((dir, name) -> name.startsWith("upload_") && name.endsWith(".tmp"));
        if (files == null) {
            return -1;
        }
        return files.length;
    }


    private static class PartCleanupServlet extends HttpServlet {

        private static final long serialVersionUID = 1L;

        private final File location;

        PartCleanupServlet(File location) {
            this.location = location;
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            String result;
            try {
                Collection<Part> parts = req.getParts();
                result = "PARTS-" + parts.size();
            } catch (IllegalStateException ise) {
                result = "ISE";
            }

            /*
             * Count the temporary files while the request is still being processed so the result does not depend on
             * the request being recycled or on GC.
             */
            result = result + "-" + countTempFiles(location);

            resp.setContentType("text/plain");
            resp.setCharacterEncoding("UTF-8");
            resp.getWriter().print(result);
        }
    }
}
