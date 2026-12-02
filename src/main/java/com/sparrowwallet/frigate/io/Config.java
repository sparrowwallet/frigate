package com.sparrowwallet.frigate.io;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.toml.TomlMapper;
import com.sparrowwallet.frigate.ConfigurationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class Config {
    private static final Logger log = LoggerFactory.getLogger(Config.class);

    public static final String TOML_CONFIG_FILENAME = "config.toml";
    public static final String JSON_CONFIG_FILENAME = "config";

    private CoreConfig core;
    private IndexConfig index;
    private ScanConfig scan;
    private ServerConfig server;
    private LimitsConfig limits;
    private DatabaseConfig database;

    private static Config INSTANCE;

    private static final TomlMapper tomlMapper = TomlMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    public Config() {
        core = new CoreConfig();
        index = new IndexConfig();
        scan = new ScanConfig();
        server = new ServerConfig();
        limits = new LimitsConfig();
        database = new DatabaseConfig();
    }

    private static File getTomlConfigFile() {
        return new File(Storage.getFrigateDir(), TOML_CONFIG_FILENAME);
    }

    private static File getJsonConfigFile() {
        return new File(Storage.getFrigateDir(), JSON_CONFIG_FILENAME);
    }

    /**
     * @throws ConfigurationException if config.toml exists but cannot be read, rather than starting with defaults the operator did not choose,
     * such as a plaintext listener, a new index or default limits
     */
    private static Config load() {
        File tomlFile = getTomlConfigFile();
        File jsonFile = getJsonConfigFile();

        if(tomlFile.exists()) {
            try {
                Config config = tomlMapper.readValue(tomlFile, Config.class);
                //an empty file is valid
                return config != null ? config : new Config();
            } catch(IOException e) {
                throw new ConfigurationException("Cannot read " + tomlFile.getAbsolutePath() + ": " + describe(e), e);
            }
        } else if(jsonFile.exists()) {
            try {
                Config config = migrateFromJson(jsonFile);
                if(config != null) {
                    saveToml(config, tomlFile);
                    File backupFile = new File(jsonFile.getPath() + ".bak");
                    jsonFile.renameTo(backupFile);
                    log.info("Migrated config from JSON to TOML (backup: {})", backupFile.getName());
                    return config;
                }
            } catch(Exception e) {
                log.error("Error migrating " + jsonFile.getAbsolutePath(), e);
            }
        } else {
            try {
                writeDefaultConfig(tomlFile);
            } catch(Exception e) {
                log.error("Error writing default config", e);
            }
        }

        return new Config();
    }

    /**
     * @return the problem, with the setting or the line where it was found
     */
    private static String describe(IOException e) {
        if(!(e instanceof JsonProcessingException processingException)) {
            return e.getMessage();
        }

        StringBuilder description = new StringBuilder(processingException.getOriginalMessage());
        if(e instanceof JsonMappingException mappingException && !mappingException.getPath().isEmpty()) {
            description.append(" (setting ").append(mappingException.getPath().stream().map(JsonMappingException.Reference::getFieldName)
                    .filter(Objects::nonNull).collect(Collectors.joining("."))).append(")");
        } else if(processingException.getLocation() != null && processingException.getLocation().getLineNr() > 0) {
            description.append(" (line ").append(processingException.getLocation().getLineNr()).append(", column ")
                    .append(processingException.getLocation().getColumnNr()).append(")");
        }
        return description.toString();
    }

    /**
     * @return the constant the value names, in any case, or null if the value is null
     * @throws ConfigurationException if it names none
     */
    private static <E extends Enum<E>> E parseEnum(Class<E> type, String setting, String value) {
        if(value == null) {
            return null;
        }
        for(E constant : type.getEnumConstants()) {
            if(constant.name().equalsIgnoreCase(value.trim())) {
                return constant;
            }
        }
        throw new ConfigurationException(setting + " must be one of " + Arrays.stream(type.getEnumConstants()).map(Enum::name).collect(Collectors.joining(", "))
                + " (got: " + value + ")");
    }

    private static Config migrateFromJson(File jsonFile) throws IOException {
        ObjectMapper jsonMapper = new ObjectMapper();
        jsonMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        JsonNode root = jsonMapper.readTree(jsonFile);

        Config config = new Config();

        if(root.has("coreServer")) {
            config.getCore().setServer(root.get("coreServer").asText());
        }
        if(root.has("coreAuthType")) {
            config.getCore().setAuthType(root.get("coreAuthType").asText());
        }
        if(root.has("coreDataDir")) {
            config.getCore().setDataDir(root.get("coreDataDir").asText());
        }
        if(root.has("coreAuth")) {
            config.getCore().setAuth(root.get("coreAuth").asText());
        }
        if(root.has("startIndexing")) {
            config.getCore().setConnect(root.get("startIndexing").asBoolean());
        }
        if(root.has("indexStartHeight")) {
            config.getIndex().setStartHeight(root.get("indexStartHeight").asInt());
        }
        if(root.has("scriptPubKeyCacheSize")) {
            int oldSize = root.get("scriptPubKeyCacheSize").asInt();
            config.getIndex().setCacheSize(formatCacheSize(oldSize));
        }

        if(root.has("batchSize")) {
            config.getScan().setBatchSize(root.get("batchSize").asInt());
        }
        if(root.has("computeBackend")) {
            config.getScan().setComputeBackend(root.get("computeBackend").asText());
        }
        if(root.has("dbThreads")) {
            config.getScan().setDbThreads(root.get("dbThreads").asInt());
        }

        if(root.has("backendElectrumServer")) {
            config.getServer().setBackendElectrumServer(root.get("backendElectrumServer").asText());
        }

        if(root.has("dbUrl")) {
            config.getDatabase().setUrl(root.get("dbUrl").asText());
        }
        if(root.has("readDbUrls")) {
            List<String> urls = new java.util.ArrayList<>();
            root.get("readDbUrls").forEach(node -> urls.add(node.asText()));
            config.getDatabase().setReadUrls(urls);
        }

        return config;
    }

    private static String formatCacheSize(int size) {
        if(size >= 1_000_000 && size % 1_000_000 == 0) {
            return (size / 1_000_000) + "M";
        } else if(size >= 1_000 && size % 1_000 == 0) {
            return (size / 1_000) + "K";
        }
        return String.valueOf(size);
    }

    static int parseCacheSize(String value) {
        if(value == null || value.isEmpty()) {
            return 10_000_000;
        }
        String s = value.trim().toUpperCase();
        if(s.endsWith("M")) {
            return (int) (Double.parseDouble(s.substring(0, s.length() - 1)) * 1_000_000);
        } else if(s.endsWith("K")) {
            return (int) (Double.parseDouble(s.substring(0, s.length() - 1)) * 1_000);
        }
        return Integer.parseInt(s);
    }

    private static void writeDefaultConfig(File tomlFile) {
        try(InputStream is = Config.class.getResourceAsStream("/config.toml.default")) {
            if(is != null) {
                Storage.createOwnerOnlyFile(tomlFile);
                //written into the file just created, as replacing it would recreate it with default permissions, and it can hold RPC credentials
                try(OutputStream os = new FileOutputStream(tomlFile)) {
                    is.transferTo(os);
                }
            }
        } catch(IOException e) {
            log.error("Error writing default config", e);
        }
    }

    private static void saveToml(Config config, File tomlFile) {
        try {
            if(!tomlFile.exists()) {
                Storage.createOwnerOnlyFile(tomlFile);
            }
            tomlMapper.writeValue(tomlFile, config);
        } catch(IOException e) {
            log.error("Error writing config", e);
        }
    }

    /**
     * Replaces the loaded configuration, so tests can run with their own settings rather than reading config.toml from the
     * Frigate home directory. Passing null makes the next get() load from the file again.
     */
    public static synchronized void setInstance(Config config) {
        INSTANCE = config;
    }

    public static synchronized Config get() {
        if(INSTANCE == null) {
            INSTANCE = load();
            INSTANCE.getServer().getAdvertisedHosts();
        }
        return INSTANCE;
    }

    public CoreConfig getCore() {
        if(core == null) {
            core = new CoreConfig();
        }
        return core;
    }

    public IndexConfig getIndex() {
        if(index == null) {
            index = new IndexConfig();
        }
        return index;
    }

    public ScanConfig getScan() {
        if(scan == null) {
            scan = new ScanConfig();
        }
        return scan;
    }

    public ServerConfig getServer() {
        if(server == null) {
            server = new ServerConfig();
        }
        return server;
    }

    public LimitsConfig getLimits() {
        if(limits == null) {
            limits = new LimitsConfig();
        }
        return limits;
    }

    public DatabaseConfig getDatabase() {
        if(database == null) {
            database = new DatabaseConfig();
        }
        return database;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CoreConfig {
        public static final int DEFAULT_RPC_REQUEST_TIMEOUT_SECONDS = 60;
        public static final int DEFAULT_RPC_BATCH_SIZE = 100;

        private Boolean connect;
        private String server;
        private String authType;
        private String dataDir;
        private String auth;
        private String zmqSequenceEndpoint;
        private Integer rpcRequestTimeoutSeconds;
        private Integer rpcBatchSize;

        public Boolean getConnect() {
            return connect;
        }

        public void setConnect(Boolean connect) {
            this.connect = connect;
        }

        @JsonIgnore
        public boolean shouldConnect() {
            return connect == null || connect;
        }

        public String getServer() {
            return server;
        }

        public void setServer(String server) {
            this.server = server;
        }

        public String getAuthType() {
            return authType;
        }

        /**
         * @throws ConfigurationException if the value is not a known auth type, rather than falling back to the default
         */
        public void setAuthType(String authType) {
            parseEnum(CoreAuthType.class, "authType", authType);
            this.authType = authType;
        }

        @JsonIgnore
        public CoreAuthType getAuthTypeEnum() {
            return parseEnum(CoreAuthType.class, "authType", authType);
        }

        public String getDataDir() {
            return dataDir;
        }

        public void setDataDir(String dataDir) {
            this.dataDir = dataDir;
        }

        @JsonIgnore
        public File getDataDirFile() {
            return dataDir != null ? new File(dataDir) : null;
        }

        public String getAuth() {
            return auth;
        }

        public void setAuth(String auth) {
            this.auth = auth;
        }

        @JsonIgnore
        public Server getServerObj() {
            return server != null ? Server.fromString(server) : null;
        }

        public String getZmqSequenceEndpoint() {
            return zmqSequenceEndpoint;
        }

        public void setZmqSequenceEndpoint(String zmqSequenceEndpoint) {
            this.zmqSequenceEndpoint = zmqSequenceEndpoint;
        }

        public Integer getRpcRequestTimeoutSeconds() {
            return rpcRequestTimeoutSeconds;
        }

        public void setRpcRequestTimeoutSeconds(Integer rpcRequestTimeoutSeconds) {
            this.rpcRequestTimeoutSeconds = rpcRequestTimeoutSeconds;
        }

        @JsonIgnore
        public int getRpcRequestTimeoutMillis() {
            int seconds = rpcRequestTimeoutSeconds != null ? rpcRequestTimeoutSeconds : DEFAULT_RPC_REQUEST_TIMEOUT_SECONDS;
            return seconds * 1000;
        }

        public Integer getRpcBatchSize() {
            return rpcBatchSize;
        }

        public void setRpcBatchSize(Integer rpcBatchSize) {
            this.rpcBatchSize = rpcBatchSize;
        }

        @JsonIgnore
        public int getRpcBatchSizeValue() {
            return rpcBatchSize != null && rpcBatchSize > 0 ? rpcBatchSize : DEFAULT_RPC_BATCH_SIZE;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class IndexConfig {
        private Integer startHeight;
        private String cacheSize;

        public Integer getStartHeight() {
            return startHeight;
        }

        public void setStartHeight(Integer startHeight) {
            this.startHeight = startHeight;
        }

        public String getCacheSize() {
            return cacheSize;
        }

        public void setCacheSize(String cacheSize) {
            this.cacheSize = cacheSize;
        }

        @JsonIgnore
        public int getCacheSizeEntries() {
            return Config.parseCacheSize(cacheSize);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ScanConfig {
        public static final int DEFAULT_BATCH_SIZE = 300_000;
        public static final int DEFAULT_MAX_LABELS = 10;
        //the extension scans at most 16 labels on a GPU, including change
        public static final int GPU_MAX_LABELS = 15;
        public static final int DEFAULT_MAX_SUBSCRIPTIONS = 100;

        private Integer batchSize;
        private String computeBackend;
        private Integer dbThreads;
        private String memoryLimit;
        private Integer maxLabels;
        private Integer maxSubscriptions;
        private Boolean metricsEnabled;

        public int getBatchSize() {
            return batchSize != null ? batchSize : DEFAULT_BATCH_SIZE;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getMaxLabels() {
            return maxLabels != null ? maxLabels : DEFAULT_MAX_LABELS;
        }

        public void setMaxLabels(Integer maxLabels) {
            this.maxLabels = maxLabels;
        }

        /**
         * @return the configured maximum, limited to what a GPU can scan unless the backend is CPU, so that a scan with more labels does not
         * fail, or fall back to the CPU on a server expected to use its GPU
         */
        @JsonIgnore
        public int getEffectiveMaxLabels() {
            return getComputeBackendEnum() == ComputeBackend.CPU ? getMaxLabels() : Math.min(getMaxLabels(), GPU_MAX_LABELS);
        }

        public int getMaxSubscriptions() {
            return maxSubscriptions != null ? maxSubscriptions : DEFAULT_MAX_SUBSCRIPTIONS;
        }

        public void setMaxSubscriptions(Integer maxSubscriptions) {
            this.maxSubscriptions = maxSubscriptions;
        }

        @JsonIgnore
        public ComputeBackend getComputeBackendEnum() {
            ComputeBackend backend = parseEnum(ComputeBackend.class, "computeBackend", computeBackend);
            return backend != null ? backend : ComputeBackend.AUTO;
        }

        public String getComputeBackend() {
            return computeBackend;
        }

        /**
         * @throws ConfigurationException if the value is not a known backend, rather than falling back to AUTO, which would skip the check that a
         * GPU is present
         */
        public void setComputeBackend(String computeBackend) {
            parseEnum(ComputeBackend.class, "computeBackend", computeBackend);
            this.computeBackend = computeBackend;
        }

        public Integer getDbThreads() {
            return dbThreads;
        }

        public void setDbThreads(Integer dbThreads) {
            this.dbThreads = dbThreads;
        }

        public String getMemoryLimit() {
            return memoryLimit;
        }

        public void setMemoryLimit(String memoryLimit) {
            this.memoryLimit = memoryLimit;
        }

        public boolean isMetricsEnabled() {
            return metricsEnabled == null || metricsEnabled;
        }

        public void setMetricsEnabled(Boolean metricsEnabled) {
            this.metricsEnabled = metricsEnabled;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ServerConfig {
        public static final int DEFAULT_BACKEND_REQUEST_TIMEOUT_SECONDS = 120;
        public static final int DEFAULT_BACKEND_RECONNECT_MAX_BACKOFF_SECONDS = 60;
        public static final int DEFAULT_BACKEND_PING_INTERVAL_SECONDS = 60;
        public static final int DEFAULT_SSL_RELOAD_SECONDS = 300;
        public static final int DEFAULT_SHUTDOWN_DRAIN_SECONDS = 10;

        private List<String> host;
        private String tcp;
        private String ssl;
        private String sslCert;
        private String sslKey;
        private String backendElectrumServer;
        private Integer backendRequestTimeoutSeconds;
        private Integer backendReconnectMaxBackoffSeconds;
        private Integer backendPingIntervalSeconds;
        private Integer sslReloadSeconds;
        private Boolean healthStatsEnabled;
        private Integer adminPort;
        private Integer shutdownDrainSeconds;
        private String donationAddress;
        private String bannerFile;
        private Boolean backendSslVerify;
        private String backendSslCertFile;

        @JsonIgnore
        private List<Server> advertisedHostsCache;

        public Object getHost() {
            if(host == null || host.isEmpty()) {
                return null;
            }
            return host.size() == 1 ? host.getFirst() : host;
        }

        @JsonSetter("host")
        public void setHost(JsonNode node) {
            if(node == null || node.isNull()) {
                this.host = null;
                return;
            }

            List<String> entries = new ArrayList<>();
            if(node.isTextual()) {
                String value = node.asText();
                if(!value.isEmpty()) {
                    entries.add(value);
                }
            } else if(node.isArray()) {
                for(JsonNode item : node) {
                    if(!item.isTextual()) {
                        throw new ConfigurationException("Each entry in 'host' under [server] must be a string (got: " + item + ")");
                    }
                    String value = item.asText();
                    if(!value.isEmpty()) {
                        entries.add(value);
                    }
                }
            } else {
                throw new ConfigurationException("'host' under [server] must be a string or array of strings (got: " + node + ")");
            }

            this.host = entries.isEmpty() ? null : entries;
        }

        @JsonIgnore
        public List<Server> getAdvertisedHosts() {
            if(advertisedHostsCache != null) {
                return advertisedHostsCache;
            }
            if(host == null || host.isEmpty()) {
                advertisedHostsCache = List.of();
                return advertisedHostsCache;
            }

            List<Server> result = new ArrayList<>();
            for(String entry : host) {
                Protocol protocol = Protocol.getProtocol(entry);
                if(protocol == null) {
                    Server tcpBind = getTcpServer();
                    if(tcpBind != null) {
                        result.add(Server.fromString(Protocol.TCP.toUrlString(entry, tcpBind.getHostAndPort().getPort())));
                    }
                    Server sslBind = getSslServer();
                    if(sslBind != null) {
                        result.add(Server.fromString(Protocol.SSL.toUrlString(entry, sslBind.getHostAndPort().getPort())));
                    }
                } else if(protocol == Protocol.TCP || protocol == Protocol.SSL) {
                    result.add(parseListener("host", entry, protocol));
                } else {
                    throw new ConfigurationException("Host advertisement '" + entry + "' under [server] must use tcp:// or ssl:// scheme");
                }
            }

            advertisedHostsCache = List.copyOf(result);
            return advertisedHostsCache;
        }

        public String getTcp() {
            return tcp;
        }

        public void setTcp(String tcp) {
            this.tcp = tcp;
        }

        @JsonSetter("port")
        public void setLegacyPort(Integer port) {
            if(port != null && this.tcp == null) {
                this.tcp = "tcp://0.0.0.0:" + port;
            }
        }

        public String getSsl() {
            return ssl;
        }

        public void setSsl(String ssl) {
            this.ssl = ssl;
        }

        @JsonIgnore
        public Server getTcpServer() {
            if(tcp == null && ssl == null) {
                return parseListener("tcp", "tcp://0.0.0.0:" + Protocol.TCP.getDefaultPort(), Protocol.TCP);
            }
            if(tcp == null || tcp.isEmpty()) {
                return null;
            }
            return parseListener("tcp", tcp, Protocol.TCP);
        }

        @JsonIgnore
        public Server getSslServer() {
            if(ssl == null || ssl.isEmpty()) {
                return null;
            }
            return parseListener("ssl", ssl, Protocol.SSL);
        }

        @JsonIgnore
        public boolean isTcpEnabled() {
            return getTcpServer() != null;
        }

        @JsonIgnore
        public boolean isSslEnabled() {
            return getSslServer() != null;
        }

        private static Server parseListener(String key, String url, Protocol expected) {
            Server server;
            try {
                server = Server.fromString(url);
            } catch(IllegalArgumentException e) {
                throw new com.sparrowwallet.frigate.ConfigurationException("Invalid " + key + " listener URL '" + url + "' under [server] in config.toml: " + e.getMessage(), e);
            }

            if(server.getProtocol() != expected) {
                throw new com.sparrowwallet.frigate.ConfigurationException("Listener '" + key + "' must use the " + expected.toUrlString() + " scheme (got '" + url + "')");
            }

            if(!server.getHostAndPort().hasPort()) {
                throw new com.sparrowwallet.frigate.ConfigurationException("Listener '" + key + "' must specify an explicit port: '" + url + "'");
            }

            return server;
        }

        public static final String DEFAULT_SSL_CERT = "cert.pem";
        public static final String DEFAULT_SSL_KEY = "key.pem";

        public String getSslCert() {
            return sslCert;
        }

        public void setSslCert(String sslCert) {
            this.sslCert = sslCert;
        }

        @JsonIgnore
        public File getSslCertFile() {
            return resolveFrigateDirPath(sslCert, DEFAULT_SSL_CERT);
        }

        public String getSslKey() {
            return sslKey;
        }

        public void setSslKey(String sslKey) {
            this.sslKey = sslKey;
        }

        @JsonIgnore
        public File getSslKeyFile() {
            return resolveFrigateDirPath(sslKey, DEFAULT_SSL_KEY);
        }

        private static File resolveFrigateDirPath(String configured, String defaultName) {
            String value = (configured == null || configured.isEmpty()) ? defaultName : configured;
            File file = new File(value);
            return file.isAbsolute() ? file : new File(Storage.getFrigateDir(), value);
        }

        public String getBackendElectrumServer() {
            return backendElectrumServer;
        }

        public void setBackendElectrumServer(String backendElectrumServer) {
            this.backendElectrumServer = backendElectrumServer;
        }

        @JsonIgnore
        public Server getBackendElectrumServerObj() {
            return backendElectrumServer != null ? Server.fromString(backendElectrumServer) : null;
        }

        public int getBackendRequestTimeoutSeconds() {
            return backendRequestTimeoutSeconds != null && backendRequestTimeoutSeconds > 0 ? backendRequestTimeoutSeconds : DEFAULT_BACKEND_REQUEST_TIMEOUT_SECONDS;
        }

        public void setBackendRequestTimeoutSeconds(Integer backendRequestTimeoutSeconds) {
            this.backendRequestTimeoutSeconds = backendRequestTimeoutSeconds;
        }

        public int getBackendReconnectMaxBackoffSeconds() {
            return backendReconnectMaxBackoffSeconds != null && backendReconnectMaxBackoffSeconds > 0 ? backendReconnectMaxBackoffSeconds : DEFAULT_BACKEND_RECONNECT_MAX_BACKOFF_SECONDS;
        }

        public void setBackendReconnectMaxBackoffSeconds(Integer backendReconnectMaxBackoffSeconds) {
            this.backendReconnectMaxBackoffSeconds = backendReconnectMaxBackoffSeconds;
        }

        public int getBackendPingIntervalSeconds() {
            return backendPingIntervalSeconds != null && backendPingIntervalSeconds > 0 ? backendPingIntervalSeconds : DEFAULT_BACKEND_PING_INTERVAL_SECONDS;
        }

        public void setBackendPingIntervalSeconds(Integer backendPingIntervalSeconds) {
            this.backendPingIntervalSeconds = backendPingIntervalSeconds;
        }

        public boolean getBackendSslVerify() {
            return backendSslVerify != null && backendSslVerify;
        }

        public void setBackendSslVerify(Boolean backendSslVerify) {
            this.backendSslVerify = backendSslVerify;
        }

        public String getBackendSslCertFile() {
            return backendSslCertFile;
        }

        public void setBackendSslCertFile(String backendSslCertFile) {
            this.backendSslCertFile = backendSslCertFile;
        }

        /**
         * @return the pinned backend certificate file, resolved like sslCert, or null if none is configured
         */
        @JsonIgnore
        public File getBackendSslCertFileObj() {
            return backendSslCertFile == null || backendSslCertFile.isBlank() ? null : resolveFrigateDirPath(backendSslCertFile, backendSslCertFile);
        }

        /**
         * @return the donation address served for server.donation_address, or empty if none is configured
         */
        public String getDonationAddress() {
            return donationAddress == null ? "" : donationAddress.trim();
        }

        public void setDonationAddress(String donationAddress) {
            this.donationAddress = donationAddress;
        }

        public String getBannerFile() {
            return bannerFile;
        }

        public void setBannerFile(String bannerFile) {
            this.bannerFile = bannerFile;
        }

        /**
         * @return the banner file served for server.banner, resolved like sslCert, or null to serve the generated banner
         */
        @JsonIgnore
        public File getBannerFileObj() {
            return bannerFile == null || bannerFile.isBlank() ? null : resolveFrigateDirPath(bannerFile, bannerFile);
        }

        /**
         * @return how long shutdown waits for sessions to finish the request they are handling before closing them
         */
        public int getShutdownDrainSeconds() {
            return shutdownDrainSeconds != null && shutdownDrainSeconds >= 0 ? shutdownDrainSeconds : DEFAULT_SHUTDOWN_DRAIN_SECONDS;
        }

        public void setShutdownDrainSeconds(Integer shutdownDrainSeconds) {
            this.shutdownDrainSeconds = shutdownDrainSeconds;
        }

        /**
         * @return the loopback port of the admin endpoint, or 0 if it is disabled (the default)
         */
        public int getAdminPort() {
            return adminPort != null && adminPort > 0 ? adminPort : 0;
        }

        public void setAdminPort(Integer adminPort) {
            this.adminPort = adminPort;
        }

        /**
         * @return whether to log the server health line every five minutes
         */
        public boolean isHealthStatsEnabled() {
            return healthStatsEnabled == null || healthStatsEnabled;
        }

        public void setHealthStatsEnabled(Boolean healthStatsEnabled) {
            this.healthStatsEnabled = healthStatsEnabled;
        }

        public int getSslReloadSeconds() {
            return sslReloadSeconds != null && sslReloadSeconds > 0 ? sslReloadSeconds : DEFAULT_SSL_RELOAD_SECONDS;
        }

        public void setSslReloadSeconds(Integer sslReloadSeconds) {
            this.sslReloadSeconds = sslReloadSeconds;
        }
    }

    /**
     * Limits protecting the Electrum server when it is open to the public: connection caps, input bounds, subscription caps,
     * idle timeout, notification queue bound and request pacing. A setting that is absent or not positive takes its default.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class LimitsConfig {
        public static final int DEFAULT_MAX_CONNECTIONS = 1_000;
        public static final int DEFAULT_MAX_CONNECTIONS_PER_IP = 12;
        public static final int DEFAULT_MAX_REQUEST_BYTES = 1_000_000;
        public static final int DEFAULT_MAX_BATCH_SIZE = 345;
        public static final int DEFAULT_MAX_RESPONSE_BYTES = 8_000_000;
        public static final int DEFAULT_SESSION_TIMEOUT_SECONDS = 600;
        public static final int DEFAULT_MAX_SUBSCRIPTIONS_PER_IP = 75_000;
        public static final long DEFAULT_MAX_SUBSCRIPTIONS = 10_000_000;
        public static final int DEFAULT_NOTIFICATION_QUEUE_SIZE = 1_000;
        public static final int DEFAULT_MAX_SCANS_PER_IP = 2;
        public static final int DEFAULT_SILENT_PAYMENTS_SUBSCRIBE_BURST = 10;
        public static final int DEFAULT_SILENT_PAYMENTS_SUBSCRIBE_INTERVAL_SECONDS = 10;
        public static final List<String> DEFAULT_EXCLUDED_SUBNETS = List.of("127.0.0.1/32", "::1/128");

        private Integer maxConnections;
        private Integer maxConnectionsPerIp;
        private Integer maxRequestBytes;
        private Integer maxBatchSize;
        private Integer maxResponseBytes;
        private Integer sessionTimeoutSeconds;
        private Integer maxSubscriptionsPerIp;
        private Long maxSubscriptions;
        private Integer notificationQueueSize;
        private Integer maxScansPerIp;
        private Integer silentPaymentsSubscribeBurst;
        private Integer silentPaymentsSubscribeIntervalSeconds;
        private List<String> excludedSubnets;

        private static int positiveOrDefault(Integer value, int defaultValue) {
            return value != null && value > 0 ? value : defaultValue;
        }

        public int getMaxConnections() {
            return positiveOrDefault(maxConnections, DEFAULT_MAX_CONNECTIONS);
        }

        public void setMaxConnections(Integer maxConnections) {
            this.maxConnections = maxConnections;
        }

        public int getMaxConnectionsPerIp() {
            return positiveOrDefault(maxConnectionsPerIp, DEFAULT_MAX_CONNECTIONS_PER_IP);
        }

        public void setMaxConnectionsPerIp(Integer maxConnectionsPerIp) {
            this.maxConnectionsPerIp = maxConnectionsPerIp;
        }

        public int getMaxRequestBytes() {
            return positiveOrDefault(maxRequestBytes, DEFAULT_MAX_REQUEST_BYTES);
        }

        public void setMaxRequestBytes(Integer maxRequestBytes) {
            this.maxRequestBytes = maxRequestBytes;
        }

        public int getMaxBatchSize() {
            return positiveOrDefault(maxBatchSize, DEFAULT_MAX_BATCH_SIZE);
        }

        public void setMaxBatchSize(Integer maxBatchSize) {
            this.maxBatchSize = maxBatchSize;
        }

        public int getMaxResponseBytes() {
            return positiveOrDefault(maxResponseBytes, DEFAULT_MAX_RESPONSE_BYTES);
        }

        public void setMaxResponseBytes(Integer maxResponseBytes) {
            this.maxResponseBytes = maxResponseBytes;
        }

        public int getSessionTimeoutSeconds() {
            return positiveOrDefault(sessionTimeoutSeconds, DEFAULT_SESSION_TIMEOUT_SECONDS);
        }

        public void setSessionTimeoutSeconds(Integer sessionTimeoutSeconds) {
            this.sessionTimeoutSeconds = sessionTimeoutSeconds;
        }

        public int getMaxSubscriptionsPerIp() {
            return positiveOrDefault(maxSubscriptionsPerIp, DEFAULT_MAX_SUBSCRIPTIONS_PER_IP);
        }

        public void setMaxSubscriptionsPerIp(Integer maxSubscriptionsPerIp) {
            this.maxSubscriptionsPerIp = maxSubscriptionsPerIp;
        }

        public long getMaxSubscriptions() {
            return maxSubscriptions != null && maxSubscriptions > 0 ? maxSubscriptions : DEFAULT_MAX_SUBSCRIPTIONS;
        }

        public void setMaxSubscriptions(Long maxSubscriptions) {
            this.maxSubscriptions = maxSubscriptions;
        }

        public int getNotificationQueueSize() {
            return positiveOrDefault(notificationQueueSize, DEFAULT_NOTIFICATION_QUEUE_SIZE);
        }

        public void setNotificationQueueSize(Integer notificationQueueSize) {
            this.notificationQueueSize = notificationQueueSize;
        }

        public int getMaxScansPerIp() {
            return positiveOrDefault(maxScansPerIp, DEFAULT_MAX_SCANS_PER_IP);
        }

        public void setMaxScansPerIp(Integer maxScansPerIp) {
            this.maxScansPerIp = maxScansPerIp;
        }

        public int getSilentPaymentsSubscribeBurst() {
            return positiveOrDefault(silentPaymentsSubscribeBurst, DEFAULT_SILENT_PAYMENTS_SUBSCRIBE_BURST);
        }

        public void setSilentPaymentsSubscribeBurst(Integer silentPaymentsSubscribeBurst) {
            this.silentPaymentsSubscribeBurst = silentPaymentsSubscribeBurst;
        }

        public int getSilentPaymentsSubscribeIntervalSeconds() {
            return positiveOrDefault(silentPaymentsSubscribeIntervalSeconds, DEFAULT_SILENT_PAYMENTS_SUBSCRIBE_INTERVAL_SECONDS);
        }

        public void setSilentPaymentsSubscribeIntervalSeconds(Integer silentPaymentsSubscribeIntervalSeconds) {
            this.silentPaymentsSubscribeIntervalSeconds = silentPaymentsSubscribeIntervalSeconds;
        }

        /**
         * @return the subnets whose clients are exempt from the per-client limits, loopback by default; an empty list exempts none
         */
        public List<String> getExcludedSubnets() {
            return excludedSubnets != null ? excludedSubnets : DEFAULT_EXCLUDED_SUBNETS;
        }

        public void setExcludedSubnets(List<String> excludedSubnets) {
            this.excludedSubnets = excludedSubnets;
        }

        /**
         * @throws com.sparrowwallet.frigate.ConfigurationException if a subnet is invalid
         */
        @JsonIgnore
        public List<Subnet> getExcludedSubnetList() {
            return getExcludedSubnets().stream().filter(subnet -> !subnet.isBlank()).map(Subnet::parse).toList();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class DatabaseConfig {
        private String url;
        private List<String> readUrls;

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public List<String> getReadUrls() {
            return readUrls;
        }

        public void setReadUrls(List<String> readUrls) {
            this.readUrls = readUrls;
        }
    }
}
