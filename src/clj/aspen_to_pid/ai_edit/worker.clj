(ns aspen-to-pid.ai-edit.worker
  (:require [clojure.java.io :as io] [clojure.data.json :as json]
            [aspen-to-pid.ai-edit.tools :as tools]
            [aspen-to-pid.ai-edit.gateway :as gateway])
  (:import (java.util.concurrent TimeUnit Semaphore)))

(defonce slots (Semaphore. 3))
(defn production? [] (= "isolated" (System/getenv "ASPEN_EDIT_RUNS")))
(defn- command [script mode]
  (if (production?)
    (do
      (when-not (or (= ["planner.cjs" "local"] [script mode])
                    (and (= ["worker.mjs" "pi"] [script mode]) (gateway/configured?)))
        (throw (ex-info "生产环境禁止调用开发机模型。" {:status 403})))
      (cond-> ["/usr/bin/python3" "-I" (.getCanonicalPath (io/file "scripts/ai-edit-worker/isolated.py"))]
        (= mode "pi") (conj "--pi")))
    ["node" (.getCanonicalPath (io/file "scripts/ai-edit-worker" script)) mode]))

(defn process! [marker script mode payload exchange]
  (when-not (.tryAcquire slots) (throw (ex-info "改图任务队列已满" {:status 429})))
  (try
    (let [pb (ProcessBuilder. ^java.util.List (command script mode))
          env (.environment pb)
          _ (if (production?)
              (do (.clear env) (.put env "PATH" "/usr/local/bin:/usr/bin:/bin"))
              (.retainAll (.keySet env) #{"PATH" "HOME" "LANG" "TMPDIR" "NODE_EXTRA_CA_CERTS"}))
          _ (.directory pb (io/file (System/getProperty "java.io.tmpdir")))
          proc (.start (doto pb (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD)))
          work (future
                 (with-open [out (io/writer (.getOutputStream proc) :encoding "UTF-8")
                             in (io/reader (.getInputStream proc) :encoding "UTF-8")]
                   (letfn [(send! [v] (.write out (str (json/write-str v) "\n")) (.flush out))]
                     (send! payload)
                     (exchange in send!))))]
      (try
        (when (= :cancelled (swap! marker #(if (= % :cancelled) % proc)))
          (throw (ex-info "任务已取消" {:status 409})))
        (let [result (try (deref work 60000 ::timeout)
                          (catch java.util.concurrent.ExecutionException e (throw (.getCause e))))]
          (when (= result ::timeout) (throw (ex-info "改图超时，请重试。" {:status 504})))
          result)
        (finally
          (when-not (.waitFor proc 350 TimeUnit/MILLISECONDS) (.destroyForcibly proc))
          (future-cancel work))))
    (finally (.release slots))))

(defn cancel! [marker]
  (let [[old _] (reset-vals! marker :cancelled)]
    (when (instance? Process old) (.destroyForcibly ^Process old))))

(defn classify! [{:keys [marker clauses mode] :as run}]
  (let [ticket (when (production?) {:id (str (random-uuid)) :expires (+ (System/currentTimeMillis) 60000)})]
    (process! marker "worker.mjs" mode (cond-> {:clauses clauses} ticket (assoc :grant (:id ticket) :provider (if (gateway/kimi?) "kimi-coding" "deepseek")))
    (fn [in send!]
      (loop [n 1 seen #{} approved nil trace [] attempt 1]
        (let [line (.readLine in)
              _ (when-not (and line (< (count line) (if ticket 128000 16000))) (throw (ex-info "Pi 进程未返回结果" {:status 503})))
              {:strs [name args done call_id requests tokens gateway_request] :as packet} (json/read-str line)]
          (cond
            gateway_request
            (do (send! (gateway/relay! (when ticket (assoc ticket :seq attempt)) packet))
                (recur n seen approved trace (inc attempt)))
            name
            (let [_ (when-not (and (= call_id n) (<= n 16)) (throw (ex-info "工具调用次数超限" {:status 429})))
                  result (tools/invoke run seen name args)]
              (send! (assoc result :call_id n))
              (recur (inc n) (conj seen name)
                     (if (and (:ok result) (= name "preview_changes")) (get args "actions") approved)
                     (conj trace name) attempt))
            :else (if (and done approved)
              {:hints approved :trace trace :requests requests :tokens tokens}
              (throw (ex-info "Pi 未能完成改图计划。请重试或使用本地模式。" {:status 503}))))))))))

(defn plan! [{:keys [marker snapshot clauses answers selection catalog geometry hints excluded positions dimensions bulk labels]}]
  (process! marker "planner.cjs" "local"
    {:clauses clauses :answers answers :hints hints :excluded excluded
     :context {:model (get snapshot "case") :pid (get snapshot "pid") :mapping (get snapshot "mapping")
               :symbols catalog :selected selection :layout geometry :positions positions :dimensions dimensions :bulk bulk
               :routes (or (when (= "pid" (get geometry "kind")) (get snapshot "pid_routes")) (get snapshot "routes")) :labels (merge labels (get snapshot "label_offsets"))
               :manualLabels (or (get snapshot "label_offsets") {}) :annotations (get snapshot "annotations")}}
    (fn [in _] (if-let [line (.readLine in)] (json/read-str line :key-fn keyword)
                   (throw (ex-info "无法计算图纸动作。" {:status 422}))))))
