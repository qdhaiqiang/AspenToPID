(ns aspen-to-pid.pid
  "基于已保存图纸生成待工程师审核的 P&ID 候选。"
  (:require [aspen-to-pid.api :as api]
            [aspen-to-pid.store :as store] [aspen-to-pid.session-store :as sessions]))

(defn proposals
  "对每条物流生成通用占位候选；不声称满足任何工程规范。"
  [version]
  (let [streams (get-in version [:snapshot "case" "streams"])
        candidate (fn [stream kind prefix function]
                    {"id" (str prefix (get stream "id")) "kind" kind "stream_id" (get stream "id")
                     "function" function "tag" nil "status" "proposed" "reviewer" nil
                     "note" "通用占位候选，是否需要及具体规格待工程师审核" "position" nil})]
    {"schema_version" "0.1.0" "source_version" (:version version)
     "items" (vec (mapcat (fn [stream] [(candidate stream "valve" "v-" "隔离阀候选")
                                        (candidate stream "instrument" "i-" "压力测点候选")]) streams))}))

(defn suggest
  "仅对当前版本生成候选；已有候选不覆盖，历史版本须先恢复。"
  [db request]
  (api/execute
   #(let [id (get-in request [:path-params :id])
          number (some-> (get-in request [:path-params :version]) parse-long)]
      (when-not (and (string? id) (re-matches #"[A-Za-z0-9-]{1,80}" id) number (pos? number))
        (throw (ex-info "图纸标识或版本无效" {:error/code :invalid})))
      (let [version (store/get-version db "drawing" id number)]
        (when-not (= (:version version) (:head_version version))
          (throw (ex-info "请先打开或恢复最新图纸版本" {:error/code :conflict})))
        (when (get-in version [:snapshot "pid"])
          (throw (ex-info "此版本已有 P&ID 候选，不能覆盖" {:error/code :conflict})))
        (api/json-response 200 {:drawing_id id :version number :pid (proposals version)
                                :session_basis (sessions/version-basis (:datasource db) id number)})))))
