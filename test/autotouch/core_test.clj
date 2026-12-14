(ns autotouch.core-test
  (:require [autotouch.core :as autotouch]
            [autotouch.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]))

(defn- read-body
  [^HttpExchange exchange]
  (let [bytes (.readAllBytes (.getRequestBody exchange))]
    (String. bytes StandardCharsets/UTF_8)))

(defn- with-mock-server
  "Start an ephemeral localhost `HttpServer`, bind `handler-fn` (receiving
  `{:method :path :headers :body :json}` and returning `{:status :body}`),
  and invoke `(f base-url recorded-requests-atom)`."
  [handler-fn f]
  (let [recorded (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext
      server "/"
      (reify HttpHandler
        (handle [_ exchange]
          (let [method (.getRequestMethod exchange)
                path (.getRawPath (.getRequestURI exchange))
                headers (into {}
                              (map (fn [^java.util.Map$Entry e]
                                     [(str/lower-case (str (.getKey e)))
                                      (vec (.getValue e))]))
                              (.entrySet (.getRequestHeaders exchange)))
                raw-body (read-body exchange)
                parsed-json (when-not (str/blank? raw-body)
                              (try (json/decode raw-body) (catch Exception _ nil)))
                req {:method method
                     :path path
                     :headers headers
                     :body raw-body
                     :json parsed-json}]
            (swap! recorded conj req)
            (let [{:keys [status body] :or {status 200 body ""}} (handler-fn req)
                  resp-str (if (string? body) body (json/encode body))
                  resp-bytes (.getBytes ^String resp-str StandardCharsets/UTF_8)]
              (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
              (.sendResponseHeaders exchange (int status) (long (alength resp-bytes)))
              (with-open [os (.getResponseBody exchange)]
                (.write os resp-bytes)))))))
    (.start server)
    (try
      (let [port (.getPort (.getAddress server))
            base-url (str "http://127.0.0.1:" port "/api")]
        (f base-url recorded))
      (finally
        (.stop server 0)))))

;; ---------------------------------------------------------------------------
;; Pure-Clojure JSON tests
;; ---------------------------------------------------------------------------

(deftest json-roundtrip-test
  (testing "encodes and decodes maps, vectors, numbers, strings, unicode, booleans, and nil"
    (let [input {:name "Acme \"Labs\"\nLine2"
                 :unicode "caf\u00e9 \u2603"
                 :count 42
                 :ratio 3.5
                 :negative -10
                 :active true
                 :deleted false
                 :empty nil
                 :tags ["sales" "b2b"]
                 :nested {:a [1 2 {:b "ok"}]}}
          encoded (json/encode input)
          decoded (json/decode encoded)]
      (is (= input decoded))))
  (testing "rejects malformed JSON"
    (is (thrown? clojure.lang.ExceptionInfo (json/decode "{bad")))
    (is (thrown? clojure.lang.ExceptionInfo (json/decode "123 trailing")))))

;; ---------------------------------------------------------------------------
;; Client validation & redaction tests
;; ---------------------------------------------------------------------------

(deftest client-config-test
  (testing "validates required api-key, base-url, and timeout"
    (is (thrown? clojure.lang.ExceptionInfo (autotouch/client "")))
    (is (thrown? clojure.lang.ExceptionInfo (autotouch/client {:api-key "   "})))
    (is (thrown? clojure.lang.ExceptionInfo (autotouch/client {:api-key "k" :base-url "ftp://bad"})))
    (is (thrown? clojure.lang.ExceptionInfo (autotouch/client {:api-key "k" :timeout-ms 0}))))
  (testing "does not leak api-key in pr-str"
    (let [c (autotouch/client {:api-key "secret-key-12345"
                               :base-url "https://app.autotouch.ai/api/"})]
      (is (= "https://app.autotouch.ai/api" (:base-url c)))
      (is (not (str/includes? (pr-str c) "secret-key-12345"))))))

;; ---------------------------------------------------------------------------
;; Auth tests
;; ---------------------------------------------------------------------------

(deftest check-auth-test
  (with-mock-server
    (fn [_req]
      {:status 200
       :body {:ok true
              :email "rep@acme.com"
              :granted_scopes ["leads:read" "leads:write" "companies:read" "companies:write"]}})
    (fn [base-url recorded]
      (let [c (autotouch/client {:api-key "at_test_key" :base-url base-url})
            resp (autotouch/check-auth c)
            req (first @recorded)]
        (is (= true (:ok resp)))
        (is (= "rep@acme.com" (:email resp)))
        (is (= "GET" (:method req)))
        (is (= "/api/auth/check" (:path req)))
        (is (= ["Bearer at_test_key"] (get-in req [:headers "authorization"])))
        (is (= ["application/json"] (get-in req [:headers "accept"])))
        (is (= [(str "autotouch-clojure/" autotouch/version)]
               (get-in req [:headers "user-agent"])))))))

;; ---------------------------------------------------------------------------
;; Leads tests
;; ---------------------------------------------------------------------------

(deftest leads-crud-and-contract-test
  (with-mock-server
    (fn [req]
      (case [(:method req) (:path req)]
        ["POST" "/api/leads/"]
        {:status 201
         :body {:id "lead_123"
                :email "alex@acme.com"
                :first_name "Alex"
                :last_name "Rivera"
                :title "VP of Sales"}}

        ["GET" "/api/leads/lead_123"]
        {:status 200
         :body {:id "lead_123"
                :email_addresses [{:address "alex@acme.com" :is_primary true}]}}

        ["PUT" "/api/leads/lead_123"]
        {:status 200
         :body {:id "lead_123" :title "SVP of Sales"}}

        ["POST" "/api/leads/lead_123/contact-channels"]
        {:status 200
         :body {:lead {:id "lead_123"
                       :email_addresses [{:address "alex@acme.com"}
                                         {:address "alex.r@acme.com"}]}}}

        ["POST" "/api/leads/query"]
        {:status 200
         :body {:leads [{:id "lead_123"
                         :email_addresses [{:address "alex@acme.com" :is_primary true}]}]
                :has_more false}}

        ["POST" "/api/leads/delete"]
        {:status 200
         :body {:success true :deleted_count 2}}

        {:status 404 :body {:detail "not found"}}))
    (fn [base-url recorded]
      (let [c (autotouch/client {:api-key "at_test_key" :base-url base-url})]
        (testing "create-lead sends POST /leads/ with snake_case wire fields"
          (let [created (autotouch/create-lead c {:email "alex@acme.com"
                                                  :first-name "Alex"
                                                  :last-name "Rivera"
                                                  :title "VP of Sales"
                                                  :company-domain "acme.com"})
                req (last @recorded)]
            (is (= "lead_123" (:id created)))
            (is (= "POST" (:method req)))
            (is (= "/api/leads/" (:path req)))
            (is (= {:email "alex@acme.com"
                    :first_name "Alex"
                    :last_name "Rivera"
                    :title "VP of Sales"
                    :company_domain "acme.com"}
                   (:json req)))))

        (testing "get-lead fetches GET /leads/{id} and primary-email extracts primary address"
          (let [lead (autotouch/get-lead c "lead_123")]
            (is (= "lead_123" (:id lead)))
            (is (= "alex@acme.com" (autotouch/primary-email lead)))))

        (testing "update-lead sends PUT /leads/{id} with scalar fields only"
          (let [updated (autotouch/update-lead c "lead_123"
                                               {:title "SVP of Sales"
                                                :first-name "Alex"
                                                :email "should-be-stripped@acme.com"
                                                :email-addresses ["ignored@acme.com"]
                                                :phone-number "+14155550100"
                                                :phone-numbers ["+14155550100"]})
                req (last @recorded)]
            (is (= "SVP of Sales" (:title updated)))
            (is (= "PUT" (:method req)))
            (is (= "/api/leads/lead_123" (:path req)))
            (is (= {:title "SVP of Sales" :first_name "Alex"} (:json req)))))

        (testing "add-lead-contact-channels sends POST /leads/{id}/contact-channels"
          (let [resp (autotouch/add-lead-contact-channels c "lead_123"
                                                          {:emails ["alex.r@acme.com"]
                                                           :phones ["+14155550199"]})
                req (last @recorded)]
            (is (= "lead_123" (get-in resp [:lead :id])))
            (is (= "POST" (:method req)))
            (is (= "/api/leads/lead_123/contact-channels" (:path req)))
            (is (= {:emails ["alex.r@acme.com"] :phones ["+14155550199"]}
                   (:json req))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (autotouch/add-lead-contact-channels c "lead_123" {}))))

        (testing "query-leads sends pagination.limit default and optional search/cursor"
          (let [page (autotouch/query-leads c {:search "acme.com" :cursor "cur_1"})
                req (last @recorded)]
            (is (= 1 (count (:leads page))))
            (is (= "POST" (:method req)))
            (is (= "/api/leads/query" (:path req)))
            (is (= {:pagination {:limit 25 :cursor "cur_1"}
                    :search "acme.com"}
                   (:json req)))))

        (testing "delete-leads sends canonical selection body"
          (let [resp (autotouch/delete-leads c ["lead_123" "lead_456"])
                req (last @recorded)]
            (is (= true (:success resp)))
            (is (= "POST" (:method req)))
            (is (= "/api/leads/delete" (:path req)))
            (is (= {:selection {:mode "ids" :ids ["lead_123" "lead_456"]}}
                   (:json req))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (autotouch/delete-leads c []))))))))

;; ---------------------------------------------------------------------------
;; Companies tests
;; ---------------------------------------------------------------------------

(deftest companies-crud-and-contract-test
  (with-mock-server
    (fn [req]
      (case [(:method req) (:path req)]
        ["POST" "/api/companies/"]
        {:status 201
         :body {:id "comp_1"
                :name "Acme Corp"
                :domain "acme.com"
                :employee_count "120"}}

        ["GET" "/api/companies/comp_1"]
        {:status 200
         :body {:id "comp_1" :name "Acme Corp" :domain "acme.com"}}

        ["PATCH" "/api/companies/comp_1"]
        {:status 200
         :body {:id "comp_1" :industry "B2B SaaS" :employee_count "150"}}

        ["POST" "/api/companies/query"]
        {:status 200
         :body {:companies [{:id "comp_1" :name "Acme Corp" :domain "acme.com"}]
                :has_more false}}

        ["POST" "/api/companies/delete"]
        {:status 200
         :body {:success true :deleted_count 1}}

        {:status 404 :body {:detail "not found"}}))
    (fn [base-url recorded]
      (let [c (autotouch/client {:api-key "at_test_key" :base-url base-url})]
        (testing "create-company coerces employee_count to string"
          (let [created (autotouch/create-company c {:name "Acme Corp"
                                                     :domain "acme.com"
                                                     :industry "Software"
                                                     :employee-count 120})
                req (last @recorded)]
            (is (= "comp_1" (:id created)))
            (is (= "POST" (:method req)))
            (is (= "/api/companies/" (:path req)))
            (is (= "120" (get-in req [:json :employee_count])))))

        (testing "get-company fetches GET /companies/{id}"
          (let [comp (autotouch/get-company c "comp_1")]
            (is (= "acme.com" (:domain comp)))))

        (testing "update-company sends PATCH /companies/{id} omitting domain and stringifying employee_count"
          (let [updated (autotouch/update-company c "comp_1"
                                                  {:domain "should-be-omitted.com"
                                                   :industry "B2B SaaS"
                                                   :employee-count 150})
                req (last @recorded)]
            (is (= "B2B SaaS" (:industry updated)))
            (is (= "PATCH" (:method req)))
            (is (= "/api/companies/comp_1" (:path req)))
            (is (not (contains? (:json req) :domain)))
            (is (= {:industry "B2B SaaS" :employee_count "150"} (:json req)))))

        (testing "query-companies sends qualified_only and limit"
          (let [page (autotouch/query-companies c {:search "acme.com" :qualified-only true :limit 10})
                req (last @recorded)]
            (is (= 1 (count (:companies page))))
            (is (= {:qualified_only true :limit 10 :search "acme.com"} (:json req)))))

        (testing "delete-companies sends canonical selection body"
          (let [resp (autotouch/delete-companies c ["comp_1"])
                req (last @recorded)]
            (is (= true (:success resp)))
            (is (= "POST" (:method req)))
            (is (= "/api/companies/delete" (:path req)))
            (is (= {:selection {:mode "ids" :ids ["comp_1"]}} (:json req)))))))))

;; ---------------------------------------------------------------------------
;; Error handling tests
;; ---------------------------------------------------------------------------

(deftest error-handling-test
  (with-mock-server
    (fn [req]
      (case (:path req)
        "/api/auth/check" {:status 401 :body {:detail "Invalid API key"}}
        "/api/leads/missing" {:status 404 :body {:detail "Lead not found"}}
        "/api/companies/rate" {:status 429 :body {:message "Too many requests"}}
        {:status 500 :body "Internal error"}))
    (fn [base-url _recorded]
      (let [c (autotouch/client {:api-key "bad_key" :base-url base-url})]
        (try
          (autotouch/check-auth c)
          (is false "Expected 401 exception")
          (catch clojure.lang.ExceptionInfo ex
            (is (autotouch/api-error? ex))
            (is (autotouch/auth-error? ex))
            (is (= 401 (:status (ex-data ex))))
            (is (= "Invalid API key" (:message (ex-data ex))))))
        (try
          (autotouch/get-lead c "missing")
          (is false "Expected 404 exception")
          (catch clojure.lang.ExceptionInfo ex
            (is (autotouch/not-found? ex))
            (is (= 404 (:status (ex-data ex))))))
        (try
          (autotouch/get-company c "rate")
          (is false "Expected 429 exception")
          (catch clojure.lang.ExceptionInfo ex
            (is (autotouch/rate-limited? ex))
            (is (= "Too many requests" (:message (ex-data ex))))))))))

(deftest upsert-lead-by-email-test
  (testing "updates scalar fields when exact email match exists"
    (with-mock-server
      (fn [req]
        (case [(:method req) (:path req)]
          ["POST" "/api/leads/query"]
          {:status 200
           :body {:leads [{:id "lead_existing"
                           :email_addresses [{:address "alex@acme.com" :is_primary true}]}]
                  :has_more false}}

          ["PUT" "/api/leads/lead_existing"]
          {:status 200
           :body {:id "lead_existing" :title "CRO"}}

          {:status 404 :body {:detail "unexpected"}}))
      (fn [base-url recorded]
        (let [c (autotouch/client {:api-key "at_test_key" :base-url base-url})
              res (autotouch/upsert-lead-by-email c "ALEX@ACME.COM" {:title "CRO" :email "ignored@acme.com"})]
          (is (= "lead_existing" (:id res)))
          (is (= "CRO" (:title res)))
          (is (= "PUT" (:method (last @recorded))))
          (is (= {:title "CRO"} (:json (last @recorded))))))))
  (testing "creates lead when no match exists"
    (with-mock-server
      (fn [req]
        (case [(:method req) (:path req)]
          ["POST" "/api/leads/query"]
          {:status 200 :body {:leads [] :has_more false}}

          ["POST" "/api/leads/"]
          {:status 201 :body {:id "lead_new" :email "new@acme.com" :title "VP Sales"}}

          {:status 404 :body {:detail "unexpected"}}))
      (fn [base-url recorded]
        (let [c (autotouch/client {:api-key "at_test_key" :base-url base-url})
              res (autotouch/upsert-lead-by-email c "new@acme.com" {:title "VP Sales"})]
          (is (= "lead_new" (:id res)))
          (is (= "POST" (:method (last @recorded))))
          (is (= "/api/leads/" (:path (last @recorded))))
          (is (= "new@acme.com" (get-in (last @recorded) [:json :email]))))))))
