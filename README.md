# Autotouch Clojure SDK

[![CI](https://github.com/Autotouch-AI/autotouch-clojure/actions/workflows/ci.yml/badge.svg)](https://github.com/Autotouch-AI/autotouch-clojure/actions/workflows/ci.yml)
[![Clojars Project](https://img.shields.io/clojars/v/io.github.autotouch-ai/autotouch.svg)](https://clojars.org/io.github.autotouch-ai/autotouch)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Official Clojure SDK for [Autotouch AI](https://www.autotouch.ai).

Autotouch is the outbound harness that puts account research, buying signals, verified emails and mobile numbers, multichannel sequences, a parallel dialer (up to 6 lines at once), and a unified inbox in one workspace—so both AI agents and reps work from the full context, whether you automate outreach or keep rep approval in the loop.

- **Zero external runtime dependencies** — built on Clojure 1.11+, JDK 11+ `java.net.http.HttpClient`, and a lightweight pure-Clojure JSON encoder/decoder (`autotouch.json`).
- **Idiomatic Clojure data** — accepts both kebab-case and snake_case request keys, returns plain maps with keyword keys, and signals API errors with structured `ex-info`.
- **Verified REST API contract** — scalar-only lead updates (`PUT /leads/{id}`), dedicated contact-channel merging (`POST /leads/{id}/contact-channels`), immutable company `domain` omitted on `PATCH`, string `employee_count` coercion, and canonical selection delete bodies.

## Installation

### `deps.edn` (Clojure CLI)

```clojure
{:deps {io.github.autotouch-ai/autotouch {:mvn/version "0.1.0"}}}
```

Or directly from Git:

```clojure
{:deps {io.github.autotouch-ai/autotouch
        {:git/url "https://github.com/Autotouch-AI/autotouch-clojure.git"
         :git/tag "v0.1.0"
         :git/sha "<commit-sha>"}}}
```

### Leiningen / Boot

```clojure
[io.github.autotouch-ai/autotouch "0.1.0"]
```

## Authentication

Generate a scoped Developer API Key in [Autotouch](https://app.autotouch.ai) (**Settings -> Developer API Keys**). See the [REST API Quickstart](https://www.autotouch.ai/docs/api/quickstart) for scopes such as `leads:read`, `leads:write`, `companies:read`, and `companies:write`.

Export `AUTOTOUCH_API_KEY` and create a client with `client-from-env`, or pass your key directly to `client`:

```bash
export AUTOTOUCH_API_KEY="your-api-key"
```

```clojure
(require '[autotouch.core :as autotouch])

(def c (autotouch/client-from-env))

;; Or pass options explicitly:
(def custom-client
  (autotouch/client {:api-key "your-api-key"
                     :base-url "https://app.autotouch.ai/api"
                     :timeout-ms 30000}))

(autotouch/check-auth c)
```

## Quickstart

### Leads

```clojure
(require '[autotouch.core :as autotouch])

(def c (autotouch/client-from-env))

;; Create a lead (POST /leads/)
(def lead
  (autotouch/create-lead c {:email "alex@acme.com"
                            :first-name "Alex"
                            :last-name "Rivera"
                            :title "VP of Sales"
                            :company-name "Acme Corp"
                            :company-domain "acme.com"
                            :lead-status "qualified"}))

;; Fetch a lead by ID (GET /leads/{id})
(autotouch/get-lead c (:id lead))

;; Update scalar profile fields only (PUT /leads/{id})
(autotouch/update-lead c (:id lead) {:title "SVP of Sales"})

;; Merge email or phone contact channels (POST /leads/{id}/contact-channels)
(autotouch/add-lead-contact-channels c (:id lead)
  {:emails ["alex.rivera@acme.com"]
   :phones ["+14155550199"]})

;; Query leads (POST /leads/query)
(def page (autotouch/query-leads c {:search "acme.com" :limit 25}))
(map autotouch/primary-email (:leads page))

;; Upsert a lead by email
(autotouch/upsert-lead-by-email c "alex@acme.com" {:title "CRO"})

;; Delete one or more leads (POST /leads/delete)
(autotouch/delete-leads c [(:id lead)])
```

### Companies

```clojure
;; Create a company (employee_count is serialized as a string)
(def company
  (autotouch/create-company c {:name "Acme Corp"
                               :domain "acme.com"
                               :industry "Software"
                               :employee-count "120"
                               :city "New York"
                               :country "United States"}))

;; Fetch a company by ID (GET /companies/{id})
(autotouch/get-company c (:id company))

;; Update mutable company fields (PATCH /companies/{id}; domain is immutable and omitted)
(autotouch/update-company c (:id company) {:industry "B2B SaaS"})

;; Query companies (POST /companies/query)
(autotouch/query-companies c {:search "acme.com"
                              :qualified-only false
                              :limit 25})

;; Delete one or more companies (POST /companies/delete)
(autotouch/delete-companies c [(:id company)])
```

### Error Handling

Non-2xx responses throw `clojure.lang.ExceptionInfo` with `:type :autotouch/api-error`:

```clojure
(try
  (autotouch/check-auth c)
  (catch clojure.lang.ExceptionInfo ex
    (cond
      (autotouch/auth-error? ex) (println "Auth failed:" (:message (ex-data ex)))
      (autotouch/not-found? ex) (println "Not found:" (:message (ex-data ex)))
      (autotouch/rate-limited? ex) (println "Rate limited:" (:message (ex-data ex)))
      (autotouch/api-error? ex) (println "API error" (:status (ex-data ex)) (:message (ex-data ex)))
      :else (throw ex))))
```

## API Reference

| Function | HTTP Endpoint | Description |
| --- | --- | --- |
| `(check-auth c)` | `GET /auth/check` | Verify credentials and inspect granted scopes |
| `(create-lead c lead)` | `POST /leads/` | Create a lead |
| `(get-lead c id)` | `GET /leads/{id}` | Retrieve a lead by ID |
| `(update-lead c id fields)` | `PUT /leads/{id}` | Update scalar profile fields on a lead |
| `(add-lead-contact-channels c id channels)` | `POST /leads/{id}/contact-channels` | Merge email or phone contact channels onto a lead |
| `(query-leads c opts)` | `POST /leads/query` | Search, filter, and paginate leads |
| `(upsert-lead-by-email c email lead)` | `POST /leads/query` + `PUT`/`POST` | Update matching lead by email or create a new lead |
| `(delete-leads c ids)` | `POST /leads/delete` | Delete one or more leads by ID |
| `(create-company c company)` | `POST /companies/` | Create a company |
| `(get-company c id)` | `GET /companies/{id}` | Retrieve a company by ID |
| `(update-company c id fields)` | `PATCH /companies/{id}` | Update mutable company fields (omits `domain`) |
| `(query-companies c opts)` | `POST /companies/query` | Search, filter, and paginate companies |
| `(delete-companies c ids)` | `POST /companies/delete` | Delete one or more companies by ID |

## Development

```bash
# Run tests
clojure -M:test

# Build JAR and POM
clojure -T:build jar
```

## Related Resources

- [Autotouch AI](https://www.autotouch.ai)
- [Documentation](https://www.autotouch.ai/docs)
- [REST API Quickstart](https://www.autotouch.ai/docs/api/quickstart)
- [Autotouch App](https://app.autotouch.ai)

## License

MIT — see [LICENSE](LICENSE).
