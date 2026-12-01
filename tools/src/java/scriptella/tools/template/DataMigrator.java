/*
 * Copyright 2006-2012 The Scriptella Project Team.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package scriptella.tools.template;

import java.io.IOException;
import java.util.Map;

/**
 * Compatibility entry point for the retired source-only migration template.
 *
 * @deprecated Since Scriptella 1.8.0. Use the CLI's {@code create-migration} command with
 * a live source database, or use Scriptella 1.7.0 for the original DataMigrator workflow.
 * Previously generated ETL files can still be executed.
 */
@Deprecated(since = "1.8.0")
public class DataMigrator extends TemplateManager {
    /**
     * Reports the replacement workflow without generating files.
     *
     * @param properties legacy template properties
     * @throws IOException always, because the template has been retired
     */
    @Override
    public void create(Map<String, ?> properties) throws IOException {
        throw new IOException("""
                The legacy DataMigrator template has been retired in Scriptella 1.8.0.

                Use the new migration generator:

                scriptella.sh create-migration --source JDBC_URL --output etl.xml

                For the original source-only DataMigrator workflow, use Scriptella 1.7.0.""");
    }
}
