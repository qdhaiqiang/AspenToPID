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
     :features {:dwg-import false :dwg-export true :dxf-import true :dxf-export true}
     :message "DWG 支持基于已保存 PFD 和 P&ID 候选图页的单向生成（ACadSharp 转换并回读校验，未在真实 AutoCAD 验证）；DWG 导入与受控回写未实现"})
  (submit-job! [_ _request]
    {:status "not-implemented" :message "CAD 适配器尚未实现"}))

(defmethod ig/init-key :aspen-to-pid.cad/adapter
  [_ _options]
  (->UnavailableAdapter))
