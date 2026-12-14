(ns autotouch.json
  "Lightweight, zero-dependency RFC 8259 JSON encoder and decoder for the
  Autotouch Clojure SDK.")

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Encoder
;; ---------------------------------------------------------------------------

(defn- escape-string
  ^String [^String s]
  (let [len (.length s)
        sb (StringBuilder. (+ len 16))]
    (.append sb \")
    (loop [i 0]
      (if (< i len)
        (let [ch (.charAt s (int i))]
          (case ch
            \" (.append sb "\\\"")
            \\ (.append sb "\\\\")
            \backspace (.append sb "\\b")
            \formfeed (.append sb "\\f")
            \newline (.append sb "\\n")
            \return (.append sb "\\r")
            \tab (.append sb "\\t")
            (if (< (int ch) 0x20)
              (.append sb (format "\\u%04x" (int ch)))
              (.append sb ch)))
          (recur (unchecked-inc i)))
        (do
          (.append sb \")
          (.toString sb))))))

(defn- key->string
  ^String [k]
  (cond
    (string? k) k
    (keyword? k) (if-let [ns-name (namespace k)]
                   (str ns-name "/" (name k))
                   (name k))
    (symbol? k) (if-let [ns-name (namespace k)]
                  (str ns-name "/" (name k))
                  (name k))
    :else (str k)))

(defn- write-value
  [^StringBuilder sb v]
  (cond
    (nil? v)
    (.append sb "null")

    (true? v)
    (.append sb "true")

    (false? v)
    (.append sb "false")

    (string? v)
    (.append sb (escape-string v))

    (keyword? v)
    (.append sb (escape-string (key->string v)))

    (symbol? v)
    (.append sb (escape-string (key->string v)))

    (instance? Double v)
    (let [d ^Double v]
      (when (or (Double/isNaN d) (Double/isInfinite d))
        (throw (ex-info "Cannot encode non-finite Double as JSON" {:value v})))
      (.append sb (str d)))

    (instance? Float v)
    (let [f ^Float v]
      (when (or (Float/isNaN f) (Float/isInfinite f))
        (throw (ex-info "Cannot encode non-finite Float as JSON" {:value v})))
      (.append sb (str f)))

    (ratio? v)
    (.append sb (str (double v)))

    (number? v)
    (.append sb (str v))

    (map? v)
    (do
      (.append sb \{)
      (loop [entries (seq v)
             first? true]
        (when entries
          (when-not first?
            (.append sb \,))
          (let [entry ^java.util.Map$Entry (first entries)]
            (.append sb (escape-string (key->string (.getKey entry))))
            (.append sb \:)
            (write-value sb (.getValue entry)))
          (recur (next entries) false)))
      (.append sb \}))

    (or (sequential? v) (set? v) (.isArray (class v)))
    (do
      (.append sb \[)
      (loop [items (seq v)
             first? true]
        (when items
          (when-not first?
            (.append sb \,))
          (write-value sb (first items))
          (recur (next items) false)))
      (.append sb \]))

    :else
    (throw (ex-info (str "Unsupported JSON value type: " (type v)) {:value v}))))

(defn encode
  "Encode a Clojure value to a JSON string."
  ^String [value]
  (let [sb (StringBuilder.)]
    (write-value sb value)
    (.toString sb)))

;; ---------------------------------------------------------------------------
;; Decoder
;; ---------------------------------------------------------------------------

(defn- json-error
  [msg ^String s pos]
  (ex-info (str "Invalid JSON at position " pos ": " msg)
           {:type :autotouch/json-parse-error
            :position pos
            :input s}))

(defn- skip-ws
  ^long [^String s ^long len ^long pos]
  (loop [i pos]
    (if (< i len)
      (let [ch (.charAt s (int i))]
        (if (or (= ch \space) (= ch \tab) (= ch \newline) (= ch \return))
          (recur (unchecked-inc i))
          i))
      i)))

(declare parse-value)

(defn- parse-hex4
  ^long [^String s ^long len ^long pos]
  (when (> (+ pos 4) len)
    (throw (json-error "Truncated unicode escape" s pos)))
  (let [hex (.substring s (int pos) (int (+ pos 4)))]
    (try
      (Integer/parseInt hex 16)
      (catch NumberFormatException _
        (throw (json-error (str "Invalid unicode escape \\u" hex) s pos))))))

(defn- parse-string
  [^String s ^long len ^long start-pos]
  (let [sb (StringBuilder.)]
    (loop [i (unchecked-inc start-pos)]
      (when (>= i len)
        (throw (json-error "Unterminated string" s start-pos)))
      (let [ch (.charAt s (int i))]
        (cond
          (= ch \")
          [(.toString sb) (unchecked-inc i)]

          (= ch \\)
          (do
            (when (>= (unchecked-inc i) len)
              (throw (json-error "Unterminated escape sequence" s i)))
            (let [esc (.charAt s (int (unchecked-inc i)))]
              (case esc
                \" (do (.append sb \") (recur (+ i 2)))
                \\ (do (.append sb \\) (recur (+ i 2)))
                \/ (do (.append sb \/) (recur (+ i 2)))
                \b (do (.append sb \backspace) (recur (+ i 2)))
                \f (do (.append sb \formfeed) (recur (+ i 2)))
                \n (do (.append sb \newline) (recur (+ i 2)))
                \r (do (.append sb \return) (recur (+ i 2)))
                \t (do (.append sb \tab) (recur (+ i 2)))
                \u (let [code-unit (parse-hex4 s len (+ i 2))]
                     (.append sb (char code-unit))
                     (recur (+ i 6)))
                (throw (json-error (str "Unknown escape \\" esc) s i)))))

          (< (int ch) 0x20)
          (throw (json-error "Unescaped control character in string" s i))

          :else
          (do
            (.append sb ch)
            (recur (unchecked-inc i))))))))

(defn- digit?
  [^long c]
  (and (>= c (int \0)) (<= c (int \9))))

(defn- parse-number
  [^String s ^long len ^long start-pos]
  (let [i (if (and (< start-pos len) (= (.charAt s (int start-pos)) \-))
            (unchecked-inc start-pos)
            start-pos)
        _ (when (or (>= i len) (not (digit? (int (.charAt s (int i))))))
            (throw (json-error "Expected digit in number" s i)))
        i (if (= (.charAt s (int i)) \0)
            (unchecked-inc i)
            (loop [p (unchecked-inc i)]
              (if (and (< p len) (digit? (int (.charAt s (int p)))))
                (recur (unchecked-inc p))
                p)))
        [float? i] (if (and (< i len) (= (.charAt s (int i)) \.))
                     (let [p (unchecked-inc i)]
                       (when (or (>= p len) (not (digit? (int (.charAt s (int p))))))
                         (throw (json-error "Expected digit after decimal point" s p)))
                       [true (loop [q (unchecked-inc p)]
                               (if (and (< q len) (digit? (int (.charAt s (int q)))))
                                 (recur (unchecked-inc q))
                                 q))])
                     [false i])
        [float? i] (if (and (< i len)
                            (let [c (.charAt s (int i))] (or (= c \e) (= c \E))))
                     (let [p (unchecked-inc i)
                           p (if (and (< p len)
                                      (let [c (.charAt s (int p))] (or (= c \+) (= c \-))))
                               (unchecked-inc p)
                               p)]
                       (when (or (>= p len) (not (digit? (int (.charAt s (int p))))))
                         (throw (json-error "Expected digit in exponent" s p)))
                       [true (loop [q (unchecked-inc p)]
                               (if (and (< q len) (digit? (int (.charAt s (int q)))))
                                 (recur (unchecked-inc q))
                                 q))])
                     [float? i])
        token (.substring s (int start-pos) (int i))
        num (if float?
              (Double/parseDouble token)
              (try
                (Long/parseLong token)
                (catch NumberFormatException _
                  (BigInteger. token))))]
    [num i]))

(defn- parse-array
  [^String s ^long len ^long start-pos keywordize?]
  (let [p (skip-ws s len (unchecked-inc start-pos))]
    (if (and (< p len) (= (.charAt s (int p)) \]))
      [[] (unchecked-inc p)]
      (loop [acc (transient [])
             pos p]
        (let [[val next-pos] (parse-value s len pos keywordize?)
              acc (conj! acc val)
              after (skip-ws s len (long next-pos))]
          (when (>= after len)
            (throw (json-error "Unterminated array" s start-pos)))
          (let [ch (.charAt s (int after))]
            (cond
              (= ch \]) [(persistent! acc) (unchecked-inc after)]
              (= ch \,) (recur acc (skip-ws s len (unchecked-inc after)))
              :else (throw (json-error (str "Expected ',' or ']' in array, got '" ch "'") s after)))))))))

(defn- parse-object
  [^String s ^long len ^long start-pos keywordize?]
  (let [p (skip-ws s len (unchecked-inc start-pos))]
    (if (and (< p len) (= (.charAt s (int p)) \}))
      [{} (unchecked-inc p)]
      (loop [acc (transient {})
             pos p]
        (when (or (>= pos len) (not= (.charAt s (int pos)) \"))
          (throw (json-error "Expected string key in object" s pos)))
        (let [[raw-k after-k] (parse-string s len pos)
              k (if keywordize? (keyword raw-k) raw-k)
              colon-pos (skip-ws s len (long after-k))]
          (when (or (>= colon-pos len) (not= (.charAt s (int colon-pos)) \:))
            (throw (json-error "Expected ':' after object key" s colon-pos)))
          (let [val-pos (skip-ws s len (unchecked-inc colon-pos))
                [val next-pos] (parse-value s len val-pos keywordize?)
                acc (assoc! acc k val)
                after (skip-ws s len (long next-pos))]
            (when (>= after len)
              (throw (json-error "Unterminated object" s start-pos)))
            (let [ch (.charAt s (int after))]
              (cond
                (= ch \}) [(persistent! acc) (unchecked-inc after)]
                (= ch \,) (recur acc (skip-ws s len (unchecked-inc after)))
                :else (throw (json-error (str "Expected ',' or '}' in object, got '" ch "'") s after))))))))))

(defn- parse-literal
  [^String s len pos ^String expected val]
  (let [pos (long pos)
        len (long len)
        end (+ pos (.length expected))]
    (if (and (<= end len) (.regionMatches s (int pos) expected 0 (.length expected)))
      [val end]
      (throw (json-error (str "Expected '" expected "'") s pos)))))

(defn- parse-value
  [^String s ^long len ^long pos keywordize?]
  (let [p (skip-ws s len pos)]
    (when (>= p len)
      (throw (json-error "Unexpected end of input" s p)))
    (case (.charAt s (int p))
      \{ (parse-object s len p keywordize?)
      \[ (parse-array s len p keywordize?)
      \" (parse-string s len p)
      \t (parse-literal s len p "true" true)
      \f (parse-literal s len p "false" false)
      \n (parse-literal s len p "null" nil)
      (let [c (.charAt s (int p))]
        (if (or (= c \-) (digit? (int c)))
          (parse-number s len p)
          (throw (json-error (str "Unexpected character '" c "'") s p)))))))

(defn decode
  "Decode a JSON string into Clojure data structures.
  Options:
  - :keywordize-keys? (default true): convert JSON object keys to keywords."
  ([s]
   (decode s {}))
  ([^String s {:keys [keywordize-keys?] :or {keywordize-keys? true}}]
   (when-not (string? s)
     (throw (ex-info "JSON input must be a string" {:value s})))
   (let [len (.length s)
         [val next-pos] (parse-value s len 0 keywordize-keys?)
         trailing (skip-ws s len (long next-pos))]
     (when (< trailing len)
       (throw (json-error "Unexpected trailing characters" s trailing)))
     val)))
