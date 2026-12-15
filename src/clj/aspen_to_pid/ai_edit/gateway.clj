(ns aspen-to-pid.ai-edit.gateway
  "The model process has no network interface to the host, API key or config.
   A turn can spend its single-use grant only on the configured chat model."
  (:require [clojure.data.json :as json] [clojure.string :as str] [clojure.java.io :as io])
  (:import [java.net URI]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Duration]
           [java.nio.file Files]
           [java.nio.file.attribute PosixFilePermissions]))

(defn- check! [ok]
  (when-not ok (throw (ex-info "改图网关未授权或超出调用限额。" {:status 403}))))

(defn kimi? [] (= "kimi-coding" (System/getenv "ASPEN_EDIT_PI_PROVIDER")))

(defn- private-file [path limit]
  (when (seq path)
    (let [f (io/file path) p (.toPath f)]
      (when (and (.isAbsolute f) (.isFile f) (.canRead f) (<= 1 (.length f) limit)
                 (not (Files/isSymbolicLink p))
                 (#{"r--------" "rw-------"} (PosixFilePermissions/toString
                                               (Files/getPosixFilePermissions p (make-array java.nio.file.LinkOption 0)))))
        (slurp f)))))

(defn- file-key []
  (if (kimi?)
    ;; Use only Pi's selected provider. Do not resolve shell, environment or
    ;; arbitrary path references in Pi settings. The sandbox never sees auth.
    (when-let [raw (private-file (str (System/getProperty "user.home") "/.pi/agent/auth.json") 65536)]
      (let [{:strs [type key]} (get (json/read-str raw) "kimi-coding")]
        (when (and (= type "api_key") (string? key) (re-matches #"[a-zA-Z0-9_./+=-]{16,512}" key)) key)))
    (when-let [raw (private-file (System/getenv "ASPEN_EDIT_DEEPSEEK_FILE") 8192)]
      (some (fn [line]
              (second (re-matches #"(?:DEEPSEEK_API_KEY=)?(sk-[a-zA-Z0-9_-]{16,200})" (str/trim line))))
            (str/split-lines raw)))))

(defn configured? []
  (try (boolean (and (.canExecute (io/file ".edit-runtime/node"))
                     (.isDirectory (io/file ".edit-runtime/node_modules"))
                     (file-key)))
       (catch Exception _ false)))

(defonce ^:private client
  (delay (-> (HttpClient/newBuilder)
             (.followRedirects HttpClient$Redirect/NEVER)
             (.connectTimeout (Duration/ofSeconds 10)) .build)))

(defn checked-payload [body]
  (let [{:strs [model tools messages]} body]
    (check! (and (= (if (kimi?) "kimi-for-coding" "deepseek-flash") model)
                 (vector? messages) (<= 1 (count messages) 36)
                 (every? #(contains? #{"system" "developer" "user" "assistant" "tool"} (get % "role")) messages)
                 (vector? tools) (= 6 (count tools))
                 (= #{"resolve_target" "get_neighborhood" "list_controls" "find_symbols" "lookup_rules" "preview_changes"}
                    (set (map #(get-in % ["function" "name"]) tools)))
                 (true? (get body "stream"))))
    (-> (select-keys body ["model" "messages" "tools" "stream"])
        (assoc "thinking" {"type" "disabled"} "max_tokens" 800 "stream_options" {"include_usage" true}))))

(defn relay! [ticket request]
  (check! (and ticket (= (:id ticket) (get request "grant"))
               (= (:seq ticket) (get request "seq")) (<= 1 (:seq ticket) 6)
               (< (System/currentTimeMillis) (:expires ticket))))
  (let [key (file-key) payload (json/write-str (checked-payload (get request "body")) :escape-unicode false)]
    (check! (and key (< (count payload) 64000)))
    (let [req (-> (HttpRequest/newBuilder (URI/create (if (kimi?)
                                            "https://api.kimi.com/coding/v1/chat/completions"
                                            "https://api.deepseek.com/chat/completions")))
                  (.timeout (Duration/ofSeconds 25))
                  (.header "User-Agent" "pi-coding-agent/1.10.0")
                  (.header "Authorization" (str "Bearer " key))
                  (.header "Content-Type" "application/json")
                  (.POST (HttpRequest$BodyPublishers/ofString payload)) .build)
          res (.send ^HttpClient @client req (HttpResponse$BodyHandlers/ofString))]
      (when-not (and (= 200 (.statusCode res)) (< (count (.body res)) 512000))
        (throw (ex-info "项目模型网关暂不可用，未修改图纸。" {:status 503})))
      {:seq (:seq ticket) :stream (.body res)})))
