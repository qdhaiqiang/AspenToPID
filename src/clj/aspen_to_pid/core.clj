(ns aspen-to-pid.core
  "管理 P0 服务生命周期。"
  (:require [aspen-to-pid.web]
            [clojure.java.io :as io]
            [integrant.core :as ig]
            [kit.edge.server.undertow])
  (:gen-class))

(defn- apply-env-overrides
  "部署时可用环境变量覆盖监听地址与端口；未设置时保持 system.edn 默认值。"
  [config]
  (let [port (some-> (System/getenv "ASPEN_P0_PORT") parse-long)
        host (System/getenv "ASPEN_P0_HOST")]
    (when (and port (or (< port 1) (> port 65535)))
      (throw (ex-info "ASPEN_P0_PORT 无效" {:error/code :invalid})))
    (cond-> config
      port (assoc-in [:server/http :port] port)
      (seq host) (assoc-in [:server/http :host] host))))

(defn start!
  "读取系统配置并启动服务，返回 Integrant 系统。"
  []
  (-> "system.edn" io/resource slurp ig/read-string apply-env-overrides ig/init))

(defn -main
  "启动本地开发服务器。"
  [& _args]
  (start!))
