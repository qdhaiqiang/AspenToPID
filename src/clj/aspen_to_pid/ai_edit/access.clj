(ns aspen-to-pid.ai-edit.access
  "Direct browser access to the isolated Pi broker. Grants never contain provider data."
  (:require [aspen-to-pid.api :as api]
            [clojure.string :as str]))

(defonce ^:private grants (atom {}))
(defonce ^:private budget (atom {}))
(defn config []
  {:host (not-empty (System/getenv "ASPEN_EDIT_HOST"))
   :clients (set (remove str/blank? (map str/trim (str/split (or (System/getenv "ASPEN_EDIT_CLIENTS") "") #","))))})

(defn direct? [request]
  (let [headers (:headers request {})]
    (and (seq (:remote-addr request))
         (not-any? #(contains? headers %) ["forwarded" "x-forwarded-for" "x-real-ip"])
         (api/same-origin? request))))

(defn- browser-id [request]
  (second (re-find #"(?:^|;\s*)aspen_pi=([a-f0-9-]{36})(?:;|$)" (get-in request [:headers "cookie"] ""))))

(defn role [request]
  (let [{:keys [host clients]} (config) ip (:remote-addr request)]
    (when (and host (seq clients) (direct? request) (= host (get-in request [:headers "host"])))
      (let [grant (get @grants (browser-id request))]
        (cond
          (clients ip) :manager
          (and (= ip (:ip grant)) (:approved grant) (> (:expires grant) (System/currentTimeMillis))) :member
          :else :visitor)))))

(defn consume! [request]
  (let [now (System/currentTimeMillis) ip (:remote-addr request)]
    (locking budget
      (let [recent (filterv #(> % (- now 60000)) (get @budget ip))]
        (when (>= (count recent) 20)
          (throw (ex-info "本分钟改图请求过多，请稍后再试。" {:status 429})))
        (swap! budget (fn [m] (assoc (into {} (filter #(> (last (val %)) (- now 60000)) m))
                                      ip (conj recent now))))))))

(defn pair [request]
  (api/execute
    (fn []
      (let [who (role request)
            body (api/body-json request)
            ip (:remote-addr request) now (System/currentTimeMillis)
            reply (fn [status data] (assoc-in (api/json-response status data) [:headers "Cache-Control"] "no-store"))]
        (locking grants
          (swap! grants #(into {} (filter (fn [[_ g]] (> (:expires g) now)) %)))
          (cond
            (and (= who :visitor) (= body {"action" "request"}))
            (let [old (browser-id request)
                  entries (filter #(and (not (:approved (val %))) (= ip (:ip (val %)))) @grants)
                  prev (some #(when (= old (key %)) (val %)) entries)]
              (cond
                prev (reply 200 {:code (:code prev)})
                (or (>= (count entries) 5) (>= (count @grants) 256))
                (reply 429 {:message "待授权申请较多，请 5 分钟后重试。"})
                :else
                (let [id (str (random-uuid))
                      code (str/upper-case (subs (str/replace (str (random-uuid)) "-" "") 0 10))]
                  (swap! grants assoc id {:ip ip :expires (+ now 300000) :code code})
                  (assoc-in (reply 200 {:code code}) [:headers "Set-Cookie"]
                            (str "aspen_pi=" id "; Path=/api; Max-Age=28800; HttpOnly; SameSite=Strict"
                                 (when (= :https (:scheme request)) "; Secure"))))))
            (and (= who :manager) (= "approve" (get body "action"))
                 (string? (get body "code")) (re-matches #"[A-F0-9]{10}" (get body "code")))
            (let [ids (keep (fn [[id g]] (when (= (get body "code") (:code g)) id)) @grants)]
              (if (= 1 (count ids))
                (do (swap! grants update (first ids) #(-> % (dissoc :code) (assoc :approved true :expires (+ now 28800000))))
                    (reply 200 {:message "已授权该浏览器 8 小时，请对方刷新页面。"}))
                (reply 400 {:message "申请码已使用、无效或过期。"})))
            :else (reply 403 {:message "此浏览器无权执行该操作。"})))))))
