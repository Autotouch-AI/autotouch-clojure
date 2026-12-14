(ns autotouch.core
  "Official Clojure SDK for the Autotouch AI REST API.

  Zero external runtime dependencies — uses JDK 11+ `java.net.http.HttpClient`
  and a lightweight pure-Clojure JSON encoder/decoder (`autotouch.json`)."
  (:require [autotouch.json :as json]
            [clojure.string :as str])
  (:import [java.net URI URLEncoder]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
            HttpResponse HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.time Duration]))

(set! *warn-on-reflection* true)

(def version
  "Semantic version of the Autotouch Clojure SDK."
  "0.1.0")

(def default-base-url
  "Default production Autotouch AI REST API base URL."
  "https://app.autotouch.ai/api")

(def default-timeout-ms
  "Default HTTP request timeout in milliseconds."
  30000)

(def env-api-key
  "Environment variable read by `client-from-env` for the Developer API Key."
  "AUTOTOUCH_API_KEY")

(def env-base-url
  "Optional environment variable read by `client-from-env` to override `default-base-url`."
  "AUTOTOUCH_BASE_URL")

;; ---------------------------------------------------------------------------
;; Client
;; ---------------------------------------------------------------------------

(defrecord AutotouchClient [api-key base-url timeout-ms user-agent ^HttpClient http-client])

(defmethod print-method AutotouchClient
  [^AutotouchClient c ^java.io.Writer w]
  (.write w (str "#autotouch.Client{:base-url " (pr-str (:base-url c)) "}")))

(defn- normalize-base-url
  ^String [raw-url]
  (let [trimmed (-> (or raw-url default-base-url) str str/trim (str/replace #"/+$" ""))]
    (when (str/blank? trimmed)
      (throw (ex-info "autotouch: base-url must not be empty"
                      {:type :autotouch/invalid-config})))
    (let [^URI uri (try
                (URI/create trimmed)
                (catch IllegalArgumentException _
                  (throw (ex-info (str "autotouch: invalid base-url " (pr-str raw-url))
                                  {:type :autotouch/invalid-config :base-url raw-url}))))
          scheme (.getScheme uri)
          host (.getHost uri)]
      (when (or (not (contains? #{"http" "https"} scheme))
                (str/blank? host))
        (throw (ex-info (str "autotouch: invalid base-url " (pr-str raw-url))
                        {:type :autotouch/invalid-config :base-url raw-url})))
      trimmed)))

(defn client
  "Create an Autotouch API client.

  Accepts either an API key string or an options map:
  - `:api-key`     (required) Developer API Key
  - `:base-url`    (optional) API base URL (default: `https://app.autotouch.ai/api`)
  - `:timeout-ms`  (optional) Request timeout in milliseconds (default: 30000)
  - `:user-agent`  (optional) Custom User-Agent header
  - `:http-client` (optional) Custom `java.net.http.HttpClient` instance"
  [config]
  (let [opts (if (string? config) {:api-key config} config)
        _ (when-not (map? opts)
            (throw (ex-info "autotouch: client config must be an API key string or map"
                            {:type :autotouch/invalid-config})))
        api-key (some-> (:api-key opts) str str/trim)
        _ (when (str/blank? api-key)
            (throw (ex-info "autotouch: api-key is required"
                            {:type :autotouch/missing-api-key})))
        base-url (normalize-base-url (:base-url opts))
        timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))
        _ (when (<= timeout-ms 0)
            (throw (ex-info "autotouch: timeout-ms must be positive"
                            {:type :autotouch/invalid-config :timeout-ms timeout-ms})))
        user-agent (let [ua (or (:user-agent opts) (str "autotouch-clojure/" version))]
                     (when (str/blank? (str ua))
                       (throw (ex-info "autotouch: user-agent must not be empty"
                                       {:type :autotouch/invalid-config})))
                     (str/trim (str ua)))
        ^HttpClient http-client (or (:http-client opts)
                                    (-> (HttpClient/newBuilder)
                                        (.connectTimeout (Duration/ofMillis timeout-ms))
                                        (.build)))]
    (->AutotouchClient api-key base-url timeout-ms user-agent http-client)))

(defn client-from-env
  "Create an Autotouch API client from `AUTOTOUCH_API_KEY` (and optional
  `AUTOTOUCH_BASE_URL`). Explicit keys in `opts` override environment values."
  ([]
   (client-from-env {}))
  ([opts]
   (let [env-key (System/getenv env-api-key)
         env-url (System/getenv env-base-url)
         merged (cond-> {:api-key env-key}
                  (not (str/blank? env-url)) (assoc :base-url env-url)
                  (map? opts) (merge opts))]
     (client merged))))

;; ---------------------------------------------------------------------------
;; Error Predicates
;; ---------------------------------------------------------------------------

(defn api-error?
  "Return true if `ex` is an `ExceptionInfo` raised for a non-2xx API response."
  [ex]
  (= :autotouch/api-error (:type (ex-data ex))))

(defn auth-error?
  "Return true if `ex` is a 401 or 403 Autotouch API error."
  [ex]
  (and (api-error? ex)
       (contains? #{401 403} (:status (ex-data ex)))))

(defn not-found?
  "Return true if `ex` is a 404 Autotouch API error."
  [ex]
  (and (api-error? ex)
       (= 404 (:status (ex-data ex)))))

(defn rate-limited?
  "Return true if `ex` is a 429 Autotouch API error."
  [ex]
  (and (api-error? ex)
       (= 429 (:status (ex-data ex)))))

;; ---------------------------------------------------------------------------
;; Internal Helpers & HTTP Transport
;; ---------------------------------------------------------------------------

(def ^:private known-wire-keys
  {:first-name "first_name"
   :last-name "last_name"
   :full-name "full_name"
   :company-name "company_name"
   :company-domain "company_domain"
   :company-id "company_id"
   :linkedin-url "linkedin_url"
   :phone-number "phone_number"
   :primary-phone "primary_phone"
   :email-addresses "email_addresses"
   :phone-numbers "phone_numbers"
   :lead-status "lead_status"
   :custom-fields "custom_fields"
   :include-count "include_count"
   :include-research-data "include_research_data"
   :visible-columns "visible_columns"
   :employee-count "employee_count"
   :zip-code "zip_code"
   :qualified-only "qualified_only"
   :include-memory "include_memory"
   :is-primary "is_primary"})

(defn- wire-key
  ^String [k]
  (cond
    (contains? known-wire-keys k) (get known-wire-keys k)
    (keyword? k) (name k)
    (string? k) k
    :else (str k)))

(defn- normalize-map-keys
  [m]
  (reduce-kv
    (fn [acc k v]
      (if (nil? v)
        acc
        (assoc acc (wire-key k) v)))
    {}
    m))

(defn- require-non-empty
  ^String [value field-name]
  (let [cleaned (some-> value str str/trim)]
    (when (str/blank? cleaned)
      (throw (ex-info (str "autotouch: " field-name " must be a non-empty string")
                      {:type :autotouch/invalid-argument :field field-name})))
    cleaned))

(defn- encode-path-segment
  ^String [^String segment]
  (str/replace (URLEncoder/encode segment (.name StandardCharsets/UTF_8)) "+" "%20"))

(defn- normalize-ids
  [ids field-name]
  (let [raw-seq (cond
                  (string? ids) [ids]
                  (or (sequential? ids) (set? ids)) ids
                  :else nil)
        cleaned (->> raw-seq
                     (map #(some-> % str str/trim))
                     (remove str/blank?)
                     vec)]
    (when (empty? cleaned)
      (throw (ex-info (str "autotouch: " field-name " must contain at least one non-empty ID")
                      {:type :autotouch/invalid-argument :field field-name})))
    cleaned))

(defn- decode-body-safe
  [^String raw]
  (if (str/blank? raw)
    nil
    (try
      (json/decode raw)
      (catch Exception _
        raw))))

(defn- extract-error-message
  [status decoded]
  (cond
    (map? decoded)
    (let [candidate (or (:detail decoded) (:message decoded) (:error decoded))]
      (cond
        (and (string? candidate) (not (str/blank? candidate))) candidate
        (some? candidate) (json/encode candidate)
        :else (str "Autotouch API request failed with HTTP " status)))

    (and (string? decoded) (not (str/blank? decoded)))
    decoded

    :else
    (str "Autotouch API request failed with HTTP " status)))

(defn- response-headers->map
  [^HttpResponse resp]
  (into {}
        (map (fn [^java.util.Map$Entry e]
               [(str/lower-case (str (.getKey e)))
                (vec (.getValue e))]))
        (.entrySet (.map (.headers resp)))))

(defn request
  "Send an authenticated JSON request to `path` (relative to `:base-url`) using
  `method` (`\"GET\"`, `\"POST\"`, `\"PUT\"`, `\"PATCH\"`, `\"DELETE\"`).

  Returns the decoded JSON response (with keyword keys) or `nil` for empty
  2xx responses. Throws `ex-info` with `:type :autotouch/api-error` on non-2xx."
  ([c method path]
   (request c method path nil))
  ([^AutotouchClient c method path body]
   (let [normalized-path (if (str/starts-with? path "/") path (str "/" path))
         full-url (str (:base-url c) normalized-path)
         http-method (str/upper-case (name method))
         has-body? (some? body)
         encoded-body (when has-body? (json/encode body))
         builder (-> (HttpRequest/newBuilder)
                     (.uri (URI/create full-url))
                     (.timeout (Duration/ofMillis (long (:timeout-ms c))))
                     (.header "Authorization" (str "Bearer " (:api-key c)))
                     (.header "Accept" "application/json")
                     (.header "User-Agent" ^String (:user-agent c)))
         _ (when has-body?
             (.header builder "Content-Type" "application/json"))
         req (-> builder
                 (.method http-method
                          (if has-body?
                            (HttpRequest$BodyPublishers/ofString ^String encoded-body StandardCharsets/UTF_8)
                            (HttpRequest$BodyPublishers/noBody)))
                 (.build))
         ^HttpClient hc (:http-client c)
         ^HttpResponse resp (.send hc req (HttpResponse$BodyHandlers/ofString StandardCharsets/UTF_8))
         status (.statusCode resp)
         raw-body ^String (.body resp)]
     (if (and (>= status 200) (< status 300))
       (when-not (str/blank? raw-body)
         (json/decode raw-body))
       (let [decoded (decode-body-safe raw-body)
             msg (extract-error-message status decoded)]
         (throw (ex-info (str "Autotouch API error (" status "): " msg)
                         {:type :autotouch/api-error
                          :status status
                          :message msg
                          :body decoded
                          :raw-body raw-body
                          :headers (response-headers->map resp)})))))))

;; ---------------------------------------------------------------------------
;; Auth
;; ---------------------------------------------------------------------------

(defn check-auth
  "Verify credentials and inspect granted API key scopes via `GET /auth/check`."
  [c]
  (request c :get "/auth/check"))

;; ---------------------------------------------------------------------------
;; Leads
;; ---------------------------------------------------------------------------

(def ^:private lead-scalar-update-fields
  #{"first_name"
    "last_name"
    "title"
    "company_name"
    "company_domain"
    "linkedin_url"
    "city"
    "state"
    "country"
    "location"
    "lead_status"
    "notes"})

(def ^:private lead-contact-channel-fields
  #{"email"
    "emails"
    "email_addresses"
    "phone"
    "phones"
    "phone_number"
    "primary_phone"
    "phone_numbers"})

(defn create-lead
  "Create a lead via `POST /leads/`."
  [c lead]
  (let [extra (:extra lead)
        base (-> (dissoc (or lead {}) :extra)
                 normalize-map-keys)
        payload (if (map? extra)
                  (merge base (normalize-map-keys extra))
                  base)]
    (request c :post "/leads/" payload)))

(defn get-lead
  "Fetch a single lead by ID via `GET /leads/{lead-id}`."
  [c lead-id]
  (let [id (require-non-empty lead-id "lead-id")]
    (request c :get (str "/leads/" (encode-path-segment id)))))

(defn update-lead
  "Update scalar profile fields on an existing lead via `PUT /leads/{lead-id}`.

  Only scalar profile fields (`first_name`, `last_name`, `title`, `company_name`,
  `company_domain`, `linkedin_url`, `city`, `state`, `country`, `location`,
  `lead_status`, `notes`, plus optional scalar entries under `:extra`) are sent.
  Contact channel fields (`email`, `email_addresses`, `phone_number`,
  `primary_phone`, `phone_numbers`, `emails`, `phones`) are omitted; use
  `add-lead-contact-channels` to merge emails or phone numbers onto a lead."
  [c lead-id fields]
  (let [id (require-non-empty lead-id "lead-id")
        extra (:extra fields)
        normalized (-> (dissoc (or fields {}) :extra)
                       normalize-map-keys)
        scalar-only (select-keys normalized lead-scalar-update-fields)
        extra-clean (when (map? extra)
                      (apply dissoc (normalize-map-keys extra)
                             (conj lead-contact-channel-fields "id" "_id")))
        payload (merge scalar-only extra-clean)]
    (request c :put (str "/leads/" (encode-path-segment id)) payload)))

(defn add-lead-contact-channels
  "Merge one or more email addresses or phone numbers onto an existing lead via
  `POST /leads/{lead-id}/contact-channels`.

  `channels` is a map accepting `:emails` (vector of email strings or objects)
  and/or `:phones` (vector of phone strings or objects)."
  [c lead-id channels]
  (let [id (require-non-empty lead-id "lead-id")
        emails (seq (:emails channels))
        phones (seq (:phones channels))
        payload (cond-> {}
                  emails (assoc "emails" (vec emails))
                  phones (assoc "phones" (vec phones)))]
    (when (empty? payload)
      (throw (ex-info "autotouch: provide at least one email or phone contact channel"
                      {:type :autotouch/invalid-argument :field "channels"})))
    (request c :post (str "/leads/" (encode-path-segment id) "/contact-channels") payload)))

(defn query-leads
  "Search, filter, and paginate leads via `POST /leads/query`.

  Options map supports:
  - `:search`                Free-text search string
  - `:filter`                Filter map
  - `:sort`                  Vector of sort maps (e.g. `[{:field \"created_at\" :order \"desc\"}]`)
  - `:limit`                 Page size (default: 25)
  - `:cursor`                Pagination cursor from previous response
  - `:include-count`         Boolean (`include_count`)
  - `:include-research-data` Boolean (`include_research_data`)
  - `:visible-columns`       Vector of column names (`visible_columns`)
  - `:extra`                 Additional top-level JSON fields"
  ([c]
   (query-leads c {}))
  ([c opts]
   (let [opts (or opts {})
         limit (or (:limit opts) 25)
         _ (when (or (not (integer? limit)) (<= limit 0))
             (throw (ex-info "autotouch: limit must be at least 1"
                             {:type :autotouch/invalid-argument :field "limit"})))
         cursor (some-> (:cursor opts) str str/trim)
         pagination (cond-> {"limit" limit}
                      (not (str/blank? cursor)) (assoc "cursor" cursor))
         include-count (if (contains? opts :include-count)
                         (:include-count opts)
                         (:include_count opts))
         include-research (if (contains? opts :include-research-data)
                            (:include-research-data opts)
                            (:include_research_data opts))
         visible-columns (or (:visible-columns opts) (:visible_columns opts))
         body (cond-> {"pagination" pagination}
                (not (str/blank? (:search opts))) (assoc "search" (:search opts))
                (some? (:filter opts)) (assoc "filter" (:filter opts))
                (seq (:sort opts)) (assoc "sort" (vec (:sort opts)))
                (some? include-count) (assoc "include_count" (boolean include-count))
                (some? include-research) (assoc "include_research_data" (boolean include-research))
                (seq visible-columns) (assoc "visible_columns" (vec visible-columns))
                (map? (:extra opts)) (merge (normalize-map-keys (:extra opts))))]
     (request c :post "/leads/query" body))))

(defn- extract-email-entry
  [entry]
  (cond
    (string? entry) (let [s (str/trim entry)] (when-not (str/blank? s) s))
    (map? entry) (let [s (some-> (or (:address entry) (:email entry)
                                     (get entry "address") (get entry "email"))
                                 str str/trim)]
                   (when-not (str/blank? s) s))
    :else nil))

(defn primary-email
  "Return the lead's primary email address, checking `:email` first and then
  `:email_addresses` (preferring entries marked `:is_primary` or `:primary`)."
  [lead]
  (when (map? lead)
    (let [direct (some-> (:email lead) str str/trim)]
      (if-not (str/blank? direct)
        direct
        (let [entries (:email_addresses lead)]
          (or (some (fn [entry]
                      (when (and (map? entry) (or (:is_primary entry) (:primary entry)))
                        (extract-email-entry entry)))
                    entries)
              (some extract-email-entry entries)))))))

(defn- matches-email?
  [lead target]
  (let [needle (str/lower-case (str/trim target))
        direct (some-> (:email lead) str str/trim str/lower-case)]
    (or (= direct needle)
        (boolean
          (some (fn [entry]
                  (= needle (some-> (extract-email-entry entry) str/lower-case)))
                (:email_addresses lead))))))

(defn upsert-lead-by-email
  "Find a lead by exact, case-insensitive email match and update its scalar
  profile fields via `PUT /leads/{lead-id}`, or create a new lead via
  `POST /leads/` if none matches."
  [c email lead]
  (let [normalized-email (require-non-empty email "email")
        page (query-leads c {:search normalized-email :limit 25})
        existing (first (filter #(and (matches-email? % normalized-email)
                                      (not (str/blank? (or (:id %) (:_id %)))))
                                (:leads page)))]
    (if existing
      (let [lead-id (or (:id existing) (:_id existing))
            scalar-fields (-> (dissoc (or lead {}) :extra)
                              normalize-map-keys
                              (select-keys lead-scalar-update-fields))]
        (if (and (empty? scalar-fields) (empty? (:extra lead)))
          existing
          (update-lead c lead-id lead)))
      (create-lead c (assoc (or lead {}) :email normalized-email)))))

(defn delete-leads
  "Delete one or more leads by ID via `POST /leads/delete` using the canonical
  selection body `{\"selection\": {\"mode\": \"ids\", \"ids\": [...]}}`."
  [c lead-ids]
  (let [ids (normalize-ids lead-ids "lead-ids")]
    (request c :post "/leads/delete"
             {"selection" {"mode" "ids"
                           "ids" ids}})))

;; ---------------------------------------------------------------------------
;; Companies
;; ---------------------------------------------------------------------------

(defn- coerce-employee-count
  [payload]
  (if (contains? payload "employee_count")
    (let [v (get payload "employee_count")]
      (if (nil? v)
        (dissoc payload "employee_count")
        (assoc payload "employee_count" (str v))))
    payload))

(defn create-company
  "Create a company via `POST /companies/`.

  `employee_count` (or `:employee-count`) is coerced to a string as required
  by the Autotouch REST API."
  [c company]
  (let [extra (:extra company)
        base (-> (dissoc (or company {}) :extra)
                 normalize-map-keys)
        merged (if (map? extra)
                 (merge base (normalize-map-keys extra))
                 base)
        payload (coerce-employee-count merged)]
    (request c :post "/companies/" payload)))

(defn get-company
  "Fetch a single company by ID via `GET /companies/{company-id}`."
  [c company-id]
  (let [id (require-non-empty company-id "company-id")]
    (request c :get (str "/companies/" (encode-path-segment id)))))

(defn update-company
  "Update mutable company fields via `PATCH /companies/{company-id}`.

  `domain` is immutable on update and is always omitted from the PATCH body.
  `employee_count` (if provided) is coerced to a string."
  [c company-id fields]
  (let [id (require-non-empty company-id "company-id")
        extra (:extra fields)
        base (-> (dissoc (or fields {}) :extra)
                 normalize-map-keys)
        merged (if (map? extra)
                 (merge base (normalize-map-keys extra))
                 base)
        payload (-> merged
                    (dissoc "domain" "id" "_id")
                    coerce-employee-count)]
    (request c :patch (str "/companies/" (encode-path-segment id)) payload)))

(defn query-companies
  "Search, filter, and paginate companies via `POST /companies/query`.

  Options map supports:
  - `:search`         Free-text search string
  - `:qualified-only` Boolean (`qualified_only`, default: false)
  - `:filter`         Filter map
  - `:sort`           Sort field name
  - `:order`          Sort direction (`\"asc\"` or `\"desc\"`)
  - `:limit`          Page size (default: 25)
  - `:offset`         Integer offset
  - `:cursor`         Pagination cursor
  - `:include-memory` Boolean (`include_memory`)
  - `:columns`        Vector of column names
  - `:extra`          Additional top-level JSON fields"
  ([c]
   (query-companies c {}))
  ([c opts]
   (let [opts (or opts {})
         limit (or (:limit opts) 25)
         _ (when (or (not (integer? limit)) (<= limit 0))
             (throw (ex-info "autotouch: limit must be at least 1"
                             {:type :autotouch/invalid-argument :field "limit"})))
         qualified-only (boolean (if (contains? opts :qualified-only)
                                   (:qualified-only opts)
                                   (:qualified_only opts)))
         include-memory (if (contains? opts :include-memory)
                          (:include-memory opts)
                          (:include_memory opts))
         cursor (some-> (:cursor opts) str str/trim)
         body (cond-> {"qualified_only" qualified-only
                       "limit" limit}
                (not (str/blank? (:search opts))) (assoc "search" (:search opts))
                (some? (:filter opts)) (assoc "filter" (:filter opts))
                (not (str/blank? (:sort opts))) (assoc "sort" (:sort opts))
                (not (str/blank? (:order opts))) (assoc "order" (:order opts))
                (some? (:offset opts)) (assoc "offset" (:offset opts))
                (not (str/blank? cursor)) (assoc "cursor" cursor)
                (some? include-memory) (assoc "include_memory" (boolean include-memory))
                (seq (:columns opts)) (assoc "columns" (vec (:columns opts)))
                (map? (:extra opts)) (merge (normalize-map-keys (:extra opts))))]
     (request c :post "/companies/query" body))))

(defn delete-companies
  "Delete one or more companies by ID via `POST /companies/delete` using the
  canonical selection body `{\"selection\": {\"mode\": \"ids\", \"ids\": [...]}}`."
  [c company-ids]
  (let [ids (normalize-ids company-ids "company-ids")]
    (request c :post "/companies/delete"
             {"selection" {"mode" "ids"
                           "ids" ids}})))
