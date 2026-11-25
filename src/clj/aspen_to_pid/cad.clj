(ns aspen-to-pid.cad
  "为未来 CAD 文件交换提供可替换的服务端适配边界。"
  (:require [integrant.core :as ig]))

(defprotocol CadAdapter
  "定义 CAD 适配器的能力查询和任务提交接口。"
  (capabilities [adapter] "返回格式与操作支持状态。")
  (submit-job! [adapter request] "提交与图纸版本绑定的交换请求并返回状态。"))

(defrecord UnavailableAdapter []
  CadAdapter
  (capabilities [_]
    {:status "partial" :adapters ["local-dxf-p0"]
     :features {:dwg-import false :dwg-export false :dxf-import true :dxf-export true}
     :message "DXF 使用独立的 P0 受控接口；DWG 与 CAD 任务尚未实现"})
  (submit-job! [_ _request]
    {:status "not-implemented" :message "CAD 适配器尚未实现"}))

(defmethod ig/init-key :aspen-to-pid.cad/adapter
  [_ _options]
  (->UnavailableAdapter))
