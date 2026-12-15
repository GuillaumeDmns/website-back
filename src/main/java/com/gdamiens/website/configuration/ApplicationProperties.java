package com.gdamiens.website.configuration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@ConfigurationProperties(prefix = "application", ignoreUnknownFields = false)
@Component
public class ApplicationProperties {
    private String idfmKey;

    private String idfmStaticKey;

    /**
     * Origin patterns allowed by CORS (e.g. {@code https://guillaumedamiens.com}, {@code http://localhost:[*]}).
     */
    private List<String> corsAllowedOrigins = new ArrayList<>();

    private final RateLimit rateLimit = new RateLimit();

    private final Quota quota = new Quota();

    private final Budget budget = new Budget();

    private final Gtfs gtfs = new Gtfs();

    private final Google google = new Google();

    private final Urls urls = new Urls();

    private final Scheduling scheduling = new Scheduling();

    private final Apps apps = new Apps();

    private final Vehicles vehicles = new Vehicles();

    private final Alerts alerts = new Alerts();

    /** Verified emails (Google) given {@code ROLE_ADMIN} when they sign in */
    private List<String> adminEmails = new ArrayList<>();

    /** Pages checked for the administration (status, response time, TLS certificate) */
    private List<String> monitoredSites = new ArrayList<>();

    /**
     * Log of the page loads of the static sites written by nginx (format {@code guillaumedamiens_pages} of
     * {@code deploy/nginx/guillaumedamiens.conf}), read for the visit counts; empty: not read
     */
    private String pagesLog = "";

    public String getIdfmKey() {
        return idfmKey;
    }

    public void setIdfmKey(String idfmKey) {
        this.idfmKey = idfmKey;
    }

    public String getIdfmStaticKey() {
        return idfmStaticKey;
    }

    public void setIdfmStaticKey(String idfmStaticKey) {
        this.idfmStaticKey = idfmStaticKey;
    }

    public List<String> getCorsAllowedOrigins() {
        return corsAllowedOrigins;
    }

    public void setCorsAllowedOrigins(List<String> corsAllowedOrigins) {
        this.corsAllowedOrigins = corsAllowedOrigins;
    }

    public Apps getApps() {
        return apps;
    }

    public Vehicles getVehicles() {
        return vehicles;
    }

    public Alerts getAlerts() {
        return alerts;
    }

    public RateLimit getRateLimit() {
        return rateLimit;
    }

    public Quota getQuota() {
        return quota;
    }

    public Budget getBudget() {
        return budget;
    }

    public Gtfs getGtfs() {
        return gtfs;
    }

    public Google getGoogle() {
        return google;
    }

    public Urls getUrls() {
        return urls;
    }

    public Scheduling getScheduling() {
        return scheduling;
    }

    public List<String> getAdminEmails() {
        return adminEmails;
    }

    public void setAdminEmails(List<String> adminEmails) {
        this.adminEmails = adminEmails;
    }

    public String getPagesLog() {
        return pagesLog;
    }

    public void setPagesLog(String pagesLog) {
        this.pagesLog = pagesLog;
    }

    public List<String> getMonitoredSites() {
        return monitoredSites;
    }

    public void setMonitoredSites(List<String> monitoredSites) {
        this.monitoredSites = monitoredSites;
    }

    /**
     * Sign-in with Google: the apps send a Google ID token, checked against Google's public keys
     */
    public static class Google {
        /** OAuth client ids whose ID tokens are accepted (web, iOS, desktop: the {@code aud} claim); none = disabled */
        private List<String> clientIds = new ArrayList<>();

        /** Google's public keys (cached), configurable for local checks */
        private String jwkSetUri = "https://www.googleapis.com/oauth2/v3/certs";

        public List<String> getClientIds() {
            return clientIds;
        }

        public void setClientIds(List<String> clientIds) {
            this.clientIds = clientIds;
        }

        public String getJwkSetUri() {
            return jwkSetUri;
        }

        public void setJwkSetUri(String jwkSetUri) {
            this.jwkSetUri = jwkSetUri;
        }

        /** Google's sign-in page and token endpoint (authorization code flow of the desktop apps), configurable for local checks */
        private String authorizationUri = "https://accounts.google.com/o/oauth2/v2/auth";

        private String tokenUri = "https://oauth2.googleapis.com/token";

        private Desktop desktop = new Desktop();

        public String getAuthorizationUri() {
            return authorizationUri;
        }

        public void setAuthorizationUri(String authorizationUri) {
            this.authorizationUri = authorizationUri;
        }

        public String getTokenUri() {
            return tokenUri;
        }

        public void setTokenUri(String tokenUri) {
            this.tokenUri = tokenUri;
        }

        public Desktop getDesktop() {
            return desktop;
        }

        public void setDesktop(Desktop desktop) {
            this.desktop = desktop;
        }

        /**
         * Sign-in of the desktop apps (Linux, Windows) through the system browser: Google comes back to this server,
         * which holds the secret of an OAuth client of type "Web application". Without secret: disabled
         */
        public static class Desktop {
            /** The web client; its ID tokens are accepted like those of {@code client-ids} */
            private String clientId = "";

            private String clientSecret = "";

            /** {@code <public URL of this API>/api/auth/google/desktop/callback}, as registered for the client at Google */
            private String redirectUri = "";

            public String getClientId() {
                return clientId;
            }

            public void setClientId(String clientId) {
                this.clientId = clientId;
            }

            public String getClientSecret() {
                return clientSecret;
            }

            public void setClientSecret(String clientSecret) {
                this.clientSecret = clientSecret;
            }

            public String getRedirectUri() {
                return redirectUri;
            }

            public void setRedirectUri(String redirectUri) {
                this.redirectUri = redirectUri;
            }
        }
    }

    /**
     * External APIs, overridden by the integration tests (local fake servers)
     */
    public static class Urls {

        /** PRIM marketplace: real time ({@code /stop-monitoring}, {@code /estimated-timetable}), traffic info ({@code /disruptions_bulk}) and Navitia ({@code /v2/navitia}) */
        private String prim = "https://prim.iledefrance-mobilites.fr/marketplace";

        /** Opendatasoft dataset of the IDFM GTFS: its metadata give the current version, its records the file */
        private String gtfsDataset = "https://data.iledefrance-mobilites.fr/api/explore/v2.1/catalog/datasets/offre-horaires-tc-gtfs-idfm";

        /** Opendatasoft export of the elevator status of the stations (open data "État des ascenseurs", static key) */
        private String elevators = "https://data.iledefrance-mobilites.fr/api/explore/v2.1/catalog/datasets/etat-des-ascenseurs/exports/json";

        /** IGN Géoplateforme geocoder (addresses, places, reverse geocoding; no key, 50 requests/s per IP) */
        private String geoplateforme = "https://data.geopf.fr/geocodage";

        /**
         * Photon geocoder on OpenStreetMap data (places: shops, cafés, cinemas, museums…; no key): komoot's public instance,
         * free for a fair use, or one of our own (the same API) by changing this
         */
        private String photon = "https://photon.komoot.io";

        /** Opendatasoft export of the IDFM stop zones (zones de correspondance = GTFS stop areas), for their town */
        private String stopZones = "https://data.iledefrance-mobilites.fr/api/explore/v2.1/catalog/datasets/zones-de-correspondance/exports/json";

        /** Vélib GBFS open data (no key) */
        private String velibGbfs = "https://velib-metropole-opendata.smovengo.cloud/opendata/Velib_Metropole";

        /**
         * Opendatasoft dataset of IDFM's traces of the rail network (public, no key): its metadata give the version, its
         * {@code /exports/geojson} the traces
         */
        private String railTraces = "https://data.iledefrance-mobilites.fr/api/explore/v2.1/catalog/datasets/traces-du-reseau-ferre-idf";

        public String getPrim() {
            return prim;
        }

        public void setPrim(String prim) {
            this.prim = prim;
        }

        public String getGtfsDataset() {
            return gtfsDataset;
        }

        public void setGtfsDataset(String gtfsDataset) {
            this.gtfsDataset = gtfsDataset;
        }

        public String getElevators() {
            return elevators;
        }

        public void setElevators(String elevators) {
            this.elevators = elevators;
        }

        public String getGeoplateforme() {
            return geoplateforme;
        }

        public void setGeoplateforme(String geoplateforme) {
            this.geoplateforme = geoplateforme;
        }

        public String getPhoton() {
            return photon;
        }

        public void setPhoton(String photon) {
            this.photon = photon;
        }

        public String getStopZones() {
            return stopZones;
        }

        public void setStopZones(String stopZones) {
            this.stopZones = stopZones;
        }

        public String getVelibGbfs() {
            return velibGbfs;
        }

        public void setVelibGbfs(String velibGbfs) {
            this.velibGbfs = velibGbfs;
        }

        public String getRailTraces() {
            return railTraces;
        }

        public void setRailTraces(String railTraces) {
            this.railTraces = railTraces;
        }
    }

    /**
     * What the apps are told at start-up ({@code GET /api/v2/app-config}): a published app can't be taken back, this is
     * how an outdated one is asked to update, a feature switched off, a message shown to everyone
     */
    public static class Apps {

        /**
         * Oldest version still supported per platform ({@code X-App-Platform}: {@code android}, {@code ios},
         * {@code web}, {@code linux}, {@code windows}, {@code macos}), as {@code X.Y.Z}; older apps ask to be updated.
         * A platform without one supports every version.
         */
        private Map<String, String> minVersions = new LinkedHashMap<>();

        /**
         * Features the apps switch off (e.g. {@code vehicles} when its quota is in danger); names unknown to an app
         * are ignored by it
         */
        private List<String> disabledFeatures = new ArrayList<>();

        /** Message shown on the apps' home page (strike, major outage, maintenance), per language; empty: none */
        private Map<String, String> notice = new LinkedHashMap<>();

        public Map<String, String> getMinVersions() {
            return minVersions;
        }

        public void setMinVersions(Map<String, String> minVersions) {
            this.minVersions = minVersions;
        }

        public List<String> getDisabledFeatures() {
            return disabledFeatures;
        }

        public void setDisabledFeatures(List<String> disabledFeatures) {
            this.disabledFeatures = disabledFeatures;
        }

        public Map<String, String> getNotice() {
            return notice;
        }

        public void setNotice(Map<String, String> notice) {
            this.notice = notice;
        }
    }

    /**
     * The administration's alerts pushed to a phone ({@code supervision/Alerts}) through ntfy
     */
    public static class Alerts {

        /** The ntfy topic's URL ({@code https://ntfy.sh/<secret topic>}); empty: no notification */
        private String ntfyUrl = "";

        /** An access token of the ntfy server, for a protected topic; empty: none */
        private String ntfyToken = "";

        /** The administration, opened from a notification */
        private String adminUrl = "https://admin.guillaumedamiens.com/";

        /** A summary of the day before pushed every morning at 8:00 (Paris) */
        private boolean dailySummary = true;

        public boolean isDailySummary() {
            return dailySummary;
        }

        public void setDailySummary(boolean dailySummary) {
            this.dailySummary = dailySummary;
        }

        public String getNtfyUrl() {
            return ntfyUrl;
        }

        public void setNtfyUrl(String ntfyUrl) {
            this.ntfyUrl = ntfyUrl;
        }

        public String getNtfyToken() {
            return ntfyToken;
        }

        public void setNtfyToken(String ntfyToken) {
            this.ntfyToken = ntfyToken;
        }

        public String getAdminUrl() {
            return adminUrl;
        }

        public void setAdminUrl(String adminUrl) {
            this.adminUrl = adminUrl;
        }
    }

    /**
     * Vehicles on the lines' maps ({@code VehicleService})
     */
    public static class Vehicles {

        /**
         * The whole network's journeys asked at once while several lines are watched ({@code NetworkVehicleFeed}), each
         * line asked alone otherwise. Off on the development machine: it shares the production's PRIM key, and two
         * network feeds would use up the day's estimated-timetable quota
         */
        private boolean networkFeed = true;

        /**
         * Share of the estimated-timetable quota {@code VehiclePacing} spreads over this server's day: 1 in production,
         * less on the development machine, whose requests are taken from the production's
         */
        private double quotaShare = 1;

        public double getQuotaShare() {
            return quotaShare;
        }

        public void setQuotaShare(double quotaShare) {
            this.quotaShare = quotaShare;
        }

        public boolean isNetworkFeed() {
            return networkFeed;
        }

        public void setNetworkFeed(boolean networkFeed) {
            this.networkFeed = networkFeed;
        }
    }

    /**
     * Background tasks (GTFS watch, cleanups); off in the integration tests, which trigger what they test
     */
    public static class Scheduling {

        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    /**
     * GTFS import
     */
    public static class Gtfs {

        /**
         * An import doesn't start below this much free disk where {@link #downloadDir} is: the new schema sits next to
         * the current one until the swap
         */
        private int minFreeDiskGb = 6;

        /**
         * Directory the GTFS zip is downloaded to and read from during an import, created when missing; the JVM's
         * temporary directory when empty. Meant to be on the database's disk, since the free disk is measured there
         */
        private String downloadDir = "";

        public int getMinFreeDiskGb() {
            return minFreeDiskGb;
        }

        public void setMinFreeDiskGb(int minFreeDiskGb) {
            this.minFreeDiskGb = minFreeDiskGb;
        }

        public String getDownloadDir() {
            return downloadDir;
        }

        public void setDownloadDir(String downloadDir) {
            this.downloadDir = downloadDir;
        }
    }

    /**
     * Partition of the daily PRIM quotas between accounts and guest devices (see {@code ApiQuota})
     */
    public static class Quota {

        /** Share of each quota the guests can use, at most 1/16 of it per hour; the accounts keep the rest */
        private double guestShare = 0.15;

        public double getGuestShare() {
            return guestShare;
        }

        public void setGuestShare(double guestShare) {
            this.guestShare = guestShare;
        }
    }

    /**
     * Usage allowed per guest device or account, on top of the per-minute rate limit
     */
    public static class Budget {

        /** Journey searches (earlier/later pages and GO recalculations included) per guest device */
        private int guestJourneysPerDay = 10;

        private int userJourneysPerDay = 150;

        private int userJourneysPerHour = 60;

        /** Guest tokens given to an IP address (mobile networks share their addresses between many devices) */
        private int guestTokensPerIpPerHour = 30;

        /**
         * Journey searches of the guest devices of one IP address: without it, an address asking for a new guest token
         * for every ten searches would use up the guests' share of the Navitia quota alone
         */
        private int guestJourneysPerIpPerDay = 100;

        public int getGuestJourneysPerDay() {
            return guestJourneysPerDay;
        }

        public void setGuestJourneysPerDay(int guestJourneysPerDay) {
            this.guestJourneysPerDay = guestJourneysPerDay;
        }

        public int getUserJourneysPerDay() {
            return userJourneysPerDay;
        }

        public void setUserJourneysPerDay(int userJourneysPerDay) {
            this.userJourneysPerDay = userJourneysPerDay;
        }

        public int getUserJourneysPerHour() {
            return userJourneysPerHour;
        }

        public void setUserJourneysPerHour(int userJourneysPerHour) {
            this.userJourneysPerHour = userJourneysPerHour;
        }

        public int getGuestJourneysPerIpPerDay() {
            return guestJourneysPerIpPerDay;
        }

        public void setGuestJourneysPerIpPerDay(int guestJourneysPerIpPerDay) {
            this.guestJourneysPerIpPerDay = guestJourneysPerIpPerDay;
        }

        public int getGuestTokensPerIpPerHour() {
            return guestTokensPerIpPerHour;
        }

        public void setGuestTokensPerIpPerHour(int guestTokensPerIpPerHour) {
            this.guestTokensPerIpPerHour = guestTokensPerIpPerHour;
        }
    }

    /**
     * Requests allowed per minute on {@code /api/**}, to protect the PRIM quota and the auth endpoints.
     */
    public static class RateLimit {

        private boolean enabled = true;

        /** Per IP, on sign-in / sign-up / token refresh / logout */
        private int authPerMinute = 10;

        /** Per account */
        private int userPerMinute = 120;

        /** Per guest device, and per IP on the other public endpoints */
        private int anonymousPerMinute = 60;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getAuthPerMinute() {
            return authPerMinute;
        }

        public void setAuthPerMinute(int authPerMinute) {
            this.authPerMinute = authPerMinute;
        }

        public int getUserPerMinute() {
            return userPerMinute;
        }

        public void setUserPerMinute(int userPerMinute) {
            this.userPerMinute = userPerMinute;
        }

        public int getAnonymousPerMinute() {
            return anonymousPerMinute;
        }

        public void setAnonymousPerMinute(int anonymousPerMinute) {
            this.anonymousPerMinute = anonymousPerMinute;
        }
    }
}
