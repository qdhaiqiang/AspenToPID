(ns aspen-to-pid.core
  "管理 P0 服务生命周期。"
  (:require [aspen-to-pid.web]
            [clojure.java.io :as io]
            [integrant.core :as ig]
            [kit.edge.server.undertow])
  (:gen-class))

(defn start!
  "读取系统配置并启动服务，返回 Integrant 系统。"
  []
  (-> "system.edn" io/resource slurp ig/read-string ig/init))

(defn -main
  "启动本地开发服务器。"
  [& _args]
  (start!))
