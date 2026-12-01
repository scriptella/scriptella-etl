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
package scriptella.tools.launcher;

import scriptella.configuration.ConfigurationEl;
import scriptella.configuration.ConfigurationException;
import scriptella.configuration.ConfigurationFactory;
import scriptella.configuration.ConnectionEl;
import scriptella.core.DriverFactory;
import scriptella.execution.EtlExecutor;
import scriptella.execution.EtlExecutorException;
import scriptella.execution.ExecutionStatistics;
import scriptella.execution.ExecutionProgress;
import scriptella.execution.JmxEtlManager;
import scriptella.expression.PropertiesSubstitutor;
import scriptella.expression.Expression;
import scriptella.interactive.ConsoleProgressIndicator;
import scriptella.interactive.LoggingConfigurer;
import scriptella.interactive.ProgressIndicator;
import scriptella.spi.AbstractScriptellaDriver;
import scriptella.tools.template.TemplateManager;
import scriptella.util.CollectionUtils;
import scriptella.util.IOUtils;
import scriptella.util.StringUtils;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.PrintStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.logging.ConsoleHandler;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;


/**
 * Command line launcher.
 *
 * @author Fyodor Kupolov
 * @version 1.0
 */
public class EtlLauncher {
    private static final Logger LOG = Logger.getLogger(EtlLauncher.class.getName());

    /**
     * Error codes returned by the launcher.
     */
    public enum ErrorCode {
        OK(0), FAILED(1), FILE_NOT_FOUND(2), UNRECOGNIZED_OPTION(3);

        ErrorCode(int code) {
            errorCode = code;
        }

        private int errorCode;

        public int getErrorCode() {
            return errorCode;
        }
    }

    public static final Formatter STD_FORMATTER = new Formatter() {
        private final MessageFormat f = new MessageFormat("{0,date} {0,time} <{1}> {2}");
        private final Object args[] = new Object[3]; //arguments for formatter
        private final StringBuffer sb = new StringBuffer();
        private final Date d = new Date();

        public synchronized String format(final LogRecord record) {
            d.setTime(record.getMillis());
            args[0] = d;
            args[1] = record.getLevel().getLocalizedName();
            args[2] = record.getMessage();

            f.format(args, sb, null);
            final Throwable err = record.getThrown();
            sb.append('\n');
            if (err != null) {
                sb.append(err.getMessage());
                sb.append('\n');
            }
            final String s = sb.toString();
            sb.setLength(0);
            return s;
        }
    };

    private java.nio.file.Path reportFile;
    private long progressIntervalMillis;
    private boolean labelProgress;
    private EtlExecutor exec = new EtlExecutor();
    private ConfigurationFactory factory = new ConfigurationFactory();
    private ProgressIndicator indicator;
    private Map<String, ?> properties;
    public static final String DEFAULT_FILE_NAME = "etl.xml";

    public EtlLauncher() {
        exec.setJmxEnabled(true); //JMX monitoring is always enabled when launcher is used
    }

    /**
     * Stream used for launcher messages. Overridable in tests.
     */
    protected PrintStream getOut() {
        return System.out;
    }

    /**
     * Stream used for launcher errors. Overridable in tests.
     */
    protected PrintStream getErr() {
        return System.err;
    }

    /**
     *
     * @param suppressStatistics true if statistics must be suppressed.
     * @see scriptella.execution.EtlExecutor#setSuppressStatistics(boolean)
     */
    public void setNoStat(boolean suppressStatistics) {
        exec.setSuppressStatistics(suppressStatistics);
    }

    /**
     * Suppress JMX MBean registration for monitoring.
     *
     * @param noJmx true if JMX should be suppressed.
     */
    public void setNoJmx(boolean noJmx) {
        exec.setJmxEnabled(!noJmx);
    }

    /**
     * Launches ETL script using command line arguments.
     *
     * @param args command line arguments.
     * @return exit error code.
     * @see System#exit(int)
     */
    ErrorCode launch(String[] args) {
        if (args.length > 0 && "inspect".equals(args[0])) {
            return InspectCommand.run(Arrays.copyOfRange(args, 1, args.length), getOut(), getErr());
        }
        if (args.length > 0 && "create-migration".equals(args[0])) {
            return CreateMigrationCommand.run(Arrays.copyOfRange(args, 1, args.length), getOut(), getErr());
        }
        if (args.length > 0 && "create-schema".equals(args[0])) {
            return CreateSchemaCommand.run(Arrays.copyOfRange(args, 1, args.length), getOut(), getErr());
        }
        reportFile = null;
        progressIntervalMillis = 0;
        labelProgress = false;
        ConsoleHandler h = new ConsoleHandler();

        h.setFormatter(STD_FORMATTER);
        h.setLevel(Level.INFO);
        boolean failed = false;
        List<File> files = new ArrayList<File>();
        ConsoleProgressIndicator indicator = new ConsoleProgressIndicator("Execution Progress");
        boolean defaultFile = false;
        boolean checkOnly = false;

        try {
            List<String> arguments = new ArrayList<String>(Arrays.asList(args));
            while (!arguments.isEmpty()) {
                String arg = arguments.get(0);
                arguments.remove(0);
                if (isHelpOption(arg)) {
                    printUsage();
                    return ErrorCode.OK;
                }
                if (handleCommonOption(arg, h)) {
                    continue;
                }
                if (isVersionOption(arg)) {
                    printVersion();
                    return ErrorCode.OK;
                }
                if (isTemplateOption(arg)) {
                    boolean hasProgress = progressIntervalMillis > 0;
                    boolean hasReport = reportFile != null;
                    for (String remaining : arguments) {
                        if ("--progress".equals(remaining) || remaining.startsWith("--progress=")) {
                            hasProgress = true;
                        }
                        if (remaining.startsWith("--report=")) {
                            hasReport = true;
                        }
                    }
                    if (hasProgress) {
                        getErr().println("--progress requires execution, not template generation");
                        return ErrorCode.UNRECOGNIZED_OPTION;
                    }
                    if (hasReport) {
                        getErr().println("--report requires execution, not template generation");
                        return ErrorCode.UNRECOGNIZED_OPTION;
                    }
                    return template(arguments);
                }
                if (isCheckOption(arg)) {
                    checkOnly = true;
                    continue;
                }
                if ("execute-sql".equals(arg) && files.isEmpty()) {
                    if (checkOnly) {
                        getErr().println("--check applies to ETL XML files, not execute-sql");
                        return ErrorCode.UNRECOGNIZED_OPTION;
                    }
                    return executeSql(arguments.toArray(new String[arguments.size()]), h);
                }
                if (arg.startsWith("-")) {
                    getErr().println("Unrecognized option " + arg);
                    return ErrorCode.UNRECOGNIZED_OPTION;
                }
                files.add(resolveFile(null, arg));
            }

            if (files.isEmpty()) { //adding default name if no files specified
                defaultFile = true;
                files.add(resolveFile(null, null));
            }
        } catch (IllegalArgumentException e) {
            getErr().println(e.getMessage());
            return ErrorCode.UNRECOGNIZED_OPTION;
        } catch (FileNotFoundException e) {
            if (defaultFile) {
                getErr().println("ETL file " + DEFAULT_FILE_NAME + " was not found.");
                getErr().println();
                getErr().println("Run with --help for usage.");
            } else {
                getErr().println(e.getMessage());
            }
            return ErrorCode.FILE_NOT_FOUND;
        }

        if (checkOnly && progressIntervalMillis > 0) {
            getErr().println("--progress requires execution, not --check");
            return ErrorCode.UNRECOGNIZED_OPTION;
        }
        if (reportFile != null && (checkOnly || files.size() != 1)) {
            getErr().println("--report requires exactly one execution");
            return ErrorCode.UNRECOGNIZED_OPTION;
        }
        if (reportFile != null) {
            try {
                if (reportOverwrites(files.get(0))) {
                    getErr().println("--report destination must differ from the ETL input file");
                    return ErrorCode.UNRECOGNIZED_OPTION;
                }
            } catch (IOException e) {
                getErr().println("Unable to verify --report destination");
                return ErrorCode.UNRECOGNIZED_OPTION;
            }
        }
        labelProgress = files.size() > 1;
        if (indicator != null) {
            setProgressIndicator(indicator);
        }

        LoggingConfigurer.configure(h);
        if (properties == null) {
            setProperties(CollectionUtils.asMap(System.getProperties()));
        }
        for (File file : files) {
            long started = System.nanoTime();
            try {
                if (checkOnly) {
                    check(file);
                    getOut().println("CHECK OK " + file);
                } else {
                    execute(file);
                }
            } catch (Exception e) {
                failed = true;
                if (checkOnly) {
                    getErr().println("CHECK FAILED " + file + ": " + failureMessage(e));
                    if (h.getLevel().intValue() < Level.INFO.intValue()) {
                        e.printStackTrace(getErr());
                    }
                } else {
                    LOG.log(Level.SEVERE,
                            "Script " + file + " execution failed after " + elapsedMillis(started) + " ms.", e);
                    if (BugReport.isPossibleBug(e)) {
                        LOG.log(Level.SEVERE, new BugReport(e).toString());
                    } else if (h.getLevel().intValue() < Level.INFO.intValue()) {
                        //Print stack trace of exception in debug mode
                        getErr().println("---------------Debug Stack Trace-----------------");
                        Throwable t = e.getCause() == null ? e : e.getCause();
                        t.printStackTrace(getErr());
                    }
                }
            }
        }
        LoggingConfigurer.remove(h);

        return failed ? ErrorCode.FAILED : ErrorCode.OK;
    }

    private boolean handleCommonOption(String arg, ConsoleHandler handler) {
        if (arg.startsWith("--report=")) {
            String path = arg.substring("--report=".length());
            if (path.length() == 0) {
                throw new IllegalArgumentException("--report requires a destination");
            }
            try {
                reportFile = java.nio.file.Paths.get(path);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Invalid --report destination", e);
            }
        } else if ("--progress".equals(arg) || arg.startsWith("--progress=")) {
            progressIntervalMillis = PeriodicProgressReporter.parseInterval(arg);
        } else if (isDebugOption(arg)) {
            handler.setLevel(Level.FINE);
        } else if (isQuietOption(arg)) {
            handler.setLevel(Level.WARNING);
        } else if (isNoStatOption(arg)) {
            setNoStat(true);
        } else if (isNoJmxOption(arg)) {
            setNoJmx(true);
        } else {
            return false;
        }
        return true;
    }

    private ErrorCode executeSql(String[] args, ConsoleHandler handler) {
        String url = null, user = null, password = null, driver = null;
        File file = null;
        boolean substitution = true, positional = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!positional && isHelpOption(arg)) {
                printSqlUsage();
                return ErrorCode.OK;
            }
            if (!positional && handleCommonOption(arg, handler)) {
                continue;
            }
            if (!positional && isVersionOption(arg)) {
                printVersion();
                return ErrorCode.OK;
            }
            if (!positional && "--".equals(arg)) {
                positional = true;
            } else if (!positional && "--no-substitution".equals(arg)) {
                substitution = false;
            } else if (!positional && ("--url".equals(arg) || "--user".equals(arg) ||
                    "--password".equals(arg) || "--driver".equals(arg))) {
                if (++i == args.length) {
                    getErr().println("Missing value for " + arg);
                    return ErrorCode.UNRECOGNIZED_OPTION;
                }
                String value = args[i];
                if ("--url".equals(arg)) { url = value; }
                else if ("--user".equals(arg)) { user = value; }
                else if ("--password".equals(arg)) { password = value; }
                else if ("--driver".equals(arg)) { driver = value; }
            } else if (!positional && arg.startsWith("-")) {
                getErr().println("Unrecognized execute-sql option " + arg);
                return ErrorCode.UNRECOGNIZED_OPTION;
            } else if (file == null) {
                file = new File(arg);
            } else {
                getErr().println("execute-sql requires exactly one SQL file");
                return ErrorCode.UNRECOGNIZED_OPTION;
            }
        }
        if (url == null || (!url.startsWith("jdbc:") && !hasLeadingSubstitution(url)) || file == null) {
            getErr().println("execute-sql requires --url jdbc:... and one SQL file");
            return ErrorCode.UNRECOGNIZED_OPTION;
        }
        if (!isFile(file)) {
            getErr().println("SQL file " + file + " was not found.");
            return ErrorCode.FILE_NOT_FOUND;
        }
        if (reportFile != null) {
            try {
                if (reportOverwrites(file)) {
                    getErr().println("--report destination must differ from the SQL input file");
                    return ErrorCode.UNRECOGNIZED_OPTION;
                }
            } catch (IOException e) {
                getErr().println("Unable to verify --report destination");
                return ErrorCode.UNRECOGNIZED_OPTION;
            }
        }
        LoggingConfigurer.configure(handler);
        long started = System.nanoTime();
        scriptella.execution.ExecutionReport report = reportFile == null ? null :
                new scriptella.execution.ExecutionReport();
        ExecutionStatistics statistics = null;
        Throwable failure = null;
        ErrorCode exitCode = ErrorCode.FAILED;
        try {
            EtlExecutor executor = EtlExecutor.newSqlFileExecutor(
                    file, url, user, password, driver, substitution);
            executor.setJmxEnabled(exec.isJmxEnabled());
            executor.setSuppressStatistics(exec.isSuppressStatistics());
            ExecutionStatistics result = executeWithProgress(executor, null);
            statistics = executor.isSuppressStatistics() ? null : result;
            if (handler.getLevel().intValue() <= Level.INFO.intValue()) {
                String completion = "Successfully executed SQL file " + file;
                if (!executor.isSuppressStatistics()) {
                    completion += ": " + result.getExecutedStatementsCount() + " statements, " +
                            result.getUpdateCount() + " rows updated (JDBC counts).";
                }
                getOut().println(completion);
            }
            exitCode = ErrorCode.OK;
        } catch (Exception | LinkageError e) {
            failure = e;
            if (e instanceof EtlExecutorException) {
                statistics = exec.isSuppressStatistics() ? null : ((EtlExecutorException) e).getStatistics();
            }
            getErr().println("SQL execution failed after " + elapsedMillis(started) + " ms: " + e.getMessage());
            if (handler.getLevel().intValue() < Level.INFO.intValue()) {
                e.printStackTrace(getErr());
            }
        } catch (Error e) {
            failure = e;
            throw e;
        } finally {
            LoggingConfigurer.remove(handler);
            if (report != null) {
                try {
                    report.complete(statistics, failure);
                    report.write(reportFile);
                } catch (IOException | RuntimeException e) {
                    printReportWriteFailure(e);
                    exitCode = ErrorCode.FAILED;
                }
            }
        }
        return exitCode;
    }

    private void printReportWriteFailure(Exception e) {
        getErr().println("Unable to write execution report " + reportFile + ": " + e.getClass().getSimpleName());
    }

    private static long elapsedMillis(long started) {
        return (System.nanoTime() - started) / 1000000;
    }

    private boolean reportOverwrites(File input) throws IOException {
        java.nio.file.Path inputPath = input.toPath().toAbsolutePath().normalize();
        java.nio.file.Path reportPath = reportFile.toAbsolutePath().normalize();
        return inputPath.equals(reportPath) ||
                (java.nio.file.Files.exists(reportPath) && java.nio.file.Files.isSameFile(inputPath, reportPath));
    }

    private static boolean hasLeadingSubstitution(String value) {
        if (!value.startsWith("$")) {
            return false;
        }
        String reference = value.substring(1);
        if (PropertiesSubstitutor.PROP_PTR.matcher(reference).lookingAt()) {
            return true;
        }
        java.util.regex.Matcher expression = PropertiesSubstitutor.EXPR_PTR.matcher(reference);
        if (expression.lookingAt()) {
            try {
                Expression.compile(expression.group(1));
                return true;
            } catch (Expression.ParseException e) {
                return false;
            }
        }
        return false;
    }

    private void printSqlUsage() {
        getOut().println("Usage: scriptella.sh execute-sql --url jdbc:... [options] file.sql");
        getOut().println("Executes DDL and updates against a database.");
        getOut().println("  -h, --help           Show this help");
        getOut().println("  --user NAME           JDBC username");
        getOut().println("  --password VALUE      JDBC password (convenience syntax; may be visible in shell history/process listings)");
        getOut().println("                        Prefer --password '${env.DB_PASSWORD}' so the secret stays in the environment.");
        getOut().println("  --driver CLASS        Load a JDBC driver class (JAR must be in lib/ or classpath)");
        getOut().println("  --no-substitution     Preserve literal dollar and question-mark expressions");
        getOut().println("  --report=FILE         Write a JSON execution report");
        getOut().println("  --progress[=Ns|Nm]    Periodic statements/throughput on stderr (default 30s, minimum 1s)");
        getOut().println("  -d, --debug           Enable debug logging and error stack traces");
        getOut().println("  -q, --quiet           Suppress informational output");
        getOut().println("      --no-jmx          Disable JMX registration");
        getOut().println("      --no-stat         Disable execution statistics");
        getOut().println("  -v, --version         Show version information");
        getOut().println("Use -- before a filename beginning with '-'. Common options can precede execute-sql.");
        getOut().println("Takes one UTF-8 SQL file. Property substitution is enabled by default.");
        getOut().println("Commits on success and attempts rollback on failure. DDL behavior depends on");
        getOut().println("the database. Check the target before retrying. Use ETL queries for result sets.");
        getOut().println("Completion goes to stdout and diagnostics to stderr. Reports can replace an");
        getOut().println("existing file; choose a path distinct from the SQL input.");
        getOut().println("Exit: 0 success (execution or help), 1 execution/report failure, 2 missing file, 3 invalid arguments.");
        getOut().println("Example: scriptella.sh execute-sql --url jdbc:h2:./target --user sa schema.sql");
        getOut().println("Related: create-schema --help generates DDL; inspect --help checks target metadata.");
    }

    private static boolean isHelpOption(String arg) {
        return "-h".equals(arg) || "--help".equals(arg) || "-help".equals(arg);
    }

    private static boolean isDebugOption(String arg) {
        return "-d".equals(arg) || "--debug".equals(arg) || "-debug".equals(arg);
    }

    private static boolean isQuietOption(String arg) {
        return "-q".equals(arg) || "--quiet".equals(arg) || "-quiet".equals(arg);
    }

    private static boolean isVersionOption(String arg) {
        return "-v".equals(arg) || "--version".equals(arg) || "-version".equals(arg);
    }

    private static boolean isTemplateOption(String arg) {
        return "-t".equals(arg) || "--template".equals(arg) || "-template".equals(arg);
    }

    private static boolean isNoStatOption(String arg) {
        return "--no-stat".equals(arg) || "-nostat".equals(arg);
    }

    private static boolean isNoJmxOption(String arg) {
        return "--no-jmx".equals(arg) || "-nojmx".equals(arg);
    }

    private static boolean isCheckOption(String arg) {
        return "--check".equals(arg);
    }

    protected void printVersion() {
        String v = AbstractScriptellaDriver.getScriptellaVersion();
        String p = AbstractScriptellaDriver.getScriptellaTitle();
        if (p != null && v != null) {
            getOut().println(p + " Version " + v);
        } else {
            getOut().println("Scriptella version information unavailable");
        }
    }

    protected void printUsage() {
        PrintStream out = getOut();
        out.println("Scriptella ETL");
        out.println();
        out.println("A lightweight tool for moving and transforming data between databases,");
        out.println("files, and other systems using SQL and other scripting languages.");
        out.println();
        out.println("Usage:");
        out.println("  java -jar scriptella.jar [options] [<etl-file>...]");
        out.println("  scriptella.sh [options] [<etl-file>...]");
        out.println();
        out.println("Database commands (run scriptella.sh COMMAND --help):");
        out.println("  inspect           Read JDBC metadata into a JSON file");
        out.println("  create-schema     Generate target DDL from live JDBC metadata");
        out.println("  execute-sql       Apply a SQL file to a database");
        out.println("  create-migration  Generate ETL from live JDBC metadata");
        out.println("Migration order: inspect (optional), generate DDL, apply DDL, generate ETL, run ETL.");
        out.println("Running an ETL can modify databases or files.");
        out.println();
        out.println("If no ETL file is specified, Scriptella runs etl.xml from the current directory.");
        out.println();
        out.println("Examples:");
        out.println("  java -jar scriptella.jar load.etl.xml");
        out.println("  java -jar scriptella.jar -q --no-jmx load.etl.xml");
        out.println("  java -Dinput.file=data.csv -jar scriptella.jar load.etl.xml");
        out.println();
        out.println("Options:");
        out.println("  -h, --help             Show this help");
        out.println("  -v, --version          Show version information");
        out.println("  -d, --debug            Enable debug logging");
        out.println("  -q, --quiet            Suppress informational output");
        out.println("      --check            Load and statically check ETL without executing it");
        out.println("      --report=FILE      Write a JSON execution report (one ETL file)");
        out.println("      --no-stat          Disable execution statistics");
        out.println("      --progress[=Ns|Nm] Periodic statements/throughput on stderr (default 30s, minimum 1s)");
        out.println("      --no-jmx           Disable JMX registration");
        out.println("  -t, --template [name]  Create an ETL template in the current directory");
        out.println();
        out.println("Documentation:");
        out.println("  https://scriptella.org/");
    }

    protected ErrorCode template(List<String> args) {
        try {
            String name = args.isEmpty() ? null : args.get(0);
            String props = null;
            if (name != null) { //if not an option - shift the argument
                args.remove(0);
                props = args.isEmpty() ? null : args.get(0);
            }
            TemplateManager.create(name, props);
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Template generation failed", e);
            return ErrorCode.FAILED;
        }
        return ErrorCode.OK;
    }

    /**
     * Sets additional properties available for ETL.
     * <p>By default {@link System#getProperties()} is used.
     *
     * @param props properties map.
     */
    public void setProperties(final Map<String, ?> props) {
        properties = props;
    }

    public void setProgressIndicator(final ProgressIndicator indicator) {
        this.indicator = indicator;
    }

    public void execute(final File file)
            throws EtlExecutorException {
        scriptella.execution.ExecutionReport report = reportFile == null ? null :
                new scriptella.execution.ExecutionReport();
        Throwable executionFailure = null;
        ExecutionStatistics statistics = null;
        try {
            ExecutionStatistics result = executeFile(file);
            statistics = exec.isSuppressStatistics() ? null : result;
        } catch (EtlExecutorException | RuntimeException | Error e) {
            executionFailure = e;
            if (e instanceof EtlExecutorException) {
                statistics = exec.isSuppressStatistics() ? null : ((EtlExecutorException) e).getStatistics();
            }
        }

        if (report != null) {
            try {
                report.complete(statistics, executionFailure);
                report.write(reportFile);
            } catch (IOException | RuntimeException reportFailure) {
                printReportWriteFailure(reportFailure);
                if (executionFailure == null) {
                    throw new EtlExecutorException(reportFailure);
                }
                if (executionFailure != reportFailure) {
                    executionFailure.addSuppressed(reportFailure);
                }
            }
        }

        if (executionFailure instanceof EtlExecutorException) {
            throw (EtlExecutorException) executionFailure;
        }
        if (executionFailure instanceof RuntimeException) {
            throw (RuntimeException) executionFailure;
        }
        if (executionFailure instanceof Error) {
            throw (Error) executionFailure;
        }
    }

    private ExecutionStatistics executeFile(File file) throws EtlExecutorException {
        try {
            factory.setResourceURL(IOUtils.toUrl(file));
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("Wrong file path " +
                    file.getPath(), e);
        }

        factory.setExternalParameters(properties);
        final ConfigurationEl c = factory.createConfiguration();

        exec.setConfiguration(c);
        ExecutionStatistics st = executeWithProgress(exec, labelProgress ? file.toString() : null);
        if (LOG.isLoggable(Level.INFO)) {
            if (!exec.isSuppressStatistics()) {
                LOG.info("Execution statistics:\n" + st.toString());
            }
            LOG.info("Successfully executed ETL file " + file);
        }
        return st;
    }

    private ExecutionStatistics executeWithProgress(EtlExecutor executor, String label)
            throws EtlExecutorException {
        if (progressIntervalMillis == 0) {
            return executor.execute(indicator);
        }
        ExecutionProgress progress = new ExecutionProgress();
        try (PeriodicProgressReporter reporter = createProgressReporter(progressIntervalMillis, progress, label)) {
            return executor.execute(indicator, progress);
        }
    }

    PeriodicProgressReporter createProgressReporter(long intervalMillis, ExecutionProgress progress, String label) {
        return new PeriodicProgressReporter(intervalMillis, progress, getErr(), label);
    }

    /**
     * Loads and checks an ETL configuration without creating an executor
     * session or connecting any configured driver.
     */
    public void check(final File file) {
        try {
            factory.setResourceURL(IOUtils.toUrl(file));
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("Wrong file path " + file.getPath(), e);
        }

        factory.setExternalParameters(properties);
        ConfigurationEl configuration = factory.createConfiguration();
        for (ConnectionEl connection : configuration.getConnections()) {
            checkDriver(connection, configuration.getDocumentUrl());
        }
    }

    private void checkDriver(ConnectionEl connection, URL documentUrl) {
        try (URLClassLoader loader = connection.getClasspath() == null ? null :
                new URLClassLoader(
                        new scriptella.util.UrlPathTokenizer(documentUrl).split(connection.getClasspath()),
                        getClass().getClassLoader())) {
            ClassLoader parent = loader == null ? getClass().getClassLoader() : loader;
            DriverFactory.validateDriver(connection.getDriver(), parent);
        } catch (MalformedURLException e) {
            throw new ConfigurationException("Unable to resolve driver classpath for connection " +
                    connection.getId(), e);
        } catch (ClassNotFoundException e) {
            throw new ConfigurationException("Driver " + connection.getDriver() +
                    " was not found for connection " + connection.getId(), e);
        } catch (LinkageError e) {
            throw new ConfigurationException("Unable to load driver " + connection.getDriver() +
                    " for connection " + connection.getId() + ": " + e, e);
        } catch (IllegalArgumentException e) {
            throw new ConfigurationException(e.getMessage(), e);
        } catch (IOException ignored) {
            // Preserve the previous closeSilently behavior for the temporary classloader.
        }
    }

    private static String failureMessage(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    /**
     * Resolves ETL file using the following rule:
     * if specified file exists - it is returned, otherwise if file has no extension
     * <code>name</code>+&quot;.etl.xml&quot; file is checked for presence and returned.
     *
     * @param dir  parent directory, may be null.
     * @param name file name, may be null in this case default name is used.
     * @return resolved ETL file.
     * @throws FileNotFoundException if ETL file cannot be found.
     */
    public File resolveFile(File dir, String name) throws FileNotFoundException {
        File f;
        if (StringUtils.isEmpty(name)) {
            f = new File(dir, DEFAULT_FILE_NAME);
        } else {
            f = new File(dir, name);
            if (!isFile(f) && f.getName().indexOf('.') < 0) { //not a file and no extension
                f = new File(dir, name + '.' + DEFAULT_FILE_NAME);
            }
        }
        if (!isFile(f)) {
            throw new FileNotFoundException("ETL file " + f + " was not found.");
        }

        return f.getAbsoluteFile();
    }

    /**
     * Overridable for testing.
     */
    protected boolean isFile(File file) {
        return file.isFile();
    }

    public static void main(final String args[]) {
        if (args.length > 0 && "inspect".equals(args[0])) {
            System.exit(InspectCommand.runStandalone((out, err) ->
                    InspectCommand.run(Arrays.copyOfRange(args, 1, args.length), out, err)).getErrorCode());
            return;
        }
        if (args.length > 0 && "create-migration".equals(args[0])) {
            System.exit(InspectCommand.runStandalone((out, err) ->
                    CreateMigrationCommand.run(Arrays.copyOfRange(args, 1, args.length), out, err)).getErrorCode());
            return;
        }
        if (args.length > 0 && "create-schema".equals(args[0])) {
            System.exit(InspectCommand.runStandalone((out, err) ->
                    CreateSchemaCommand.run(Arrays.copyOfRange(args, 1, args.length), out, err)).getErrorCode());
            return;
        }
        EtlLauncher launcher = new EtlLauncher();
        System.exit(launcher.launch(args).getErrorCode());
    }

    /**
     * Shutdown hook for ETL cancellation.
     */
    private static class EtlShutdownHook extends Thread {
        private static final EtlShutdownHook INSTANCE = new EtlShutdownHook();

        private EtlShutdownHook() {
            setName("ETL Cancellation Thread");
        }

        public void run() {
            //if any mbean present - inform user about cancellation
            if (!JmxEtlManager.findEtlMBeans().isEmpty()) {
                System.out.println("Cancelling ETL tasks and rolling back changes...");
            }
            //Cancel all ETL task, the findEtlMBeans result may be stale 
            int i = JmxEtlManager.cancelAll();
            if (i > 1) {
                System.out.println(i + " ETL tasks cancelled");
            } else if (i == 1) {
                System.out.println("ETL cancelled");
            }
        }
    }

    static {
        //Register a system shutdown hook which cancels all
        //in-progress ETL tasks on VM exit.
        try {
            Runtime.getRuntime().addShutdownHook(EtlShutdownHook.INSTANCE);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Unable to add shutdown hook. ETL will not be rolled back on abnormal termination.", e);
        }
    }


}
