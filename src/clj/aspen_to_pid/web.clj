(ns aspen-to-pid.web
  "提供 P0 工作台与图纸、图例版本接口。"
  (:require [aspen-to-pid.api :as api]
            [aspen-to-pid.engineering-library :as library]
            [aspen-to-pid.review-events :as reviews]
            [aspen-to-pid.ai-proposal :as ai-proposal]
            [aspen-to-pid.ai-edit.runs :as runs]
            [aspen-to-pid.session-api :as session]
            [aspen-to-pid.ai-annotation :as ai-annotation]
            [aspen-to-pid.ai-bulk :as ai-bulk]
            [aspen-to-pid.ai-symbol :as ai-symbol]
            [aspen-to-pid.cad :as cad] [aspen-to-pid.dxf :as dxf]
            [aspen-to-pid.tables :as tables] [aspen-to-pid.pid :as pid] [aspen-to-pid.pfd-layout :as pfd-layout]
            [clojure.data.json :as json]
            [integrant.core :as ig]
            [reitit.ring :as ring]
            [ring.middleware.resource :refer [wrap-resource]]
            [ring.util.response :as response]))

(defn- health
  "返回服务状态，不包含客户数据。"
  [_request]
  (-> (response/response (json/write-str {:status "ok" :phase "P0" :features {:ai_edit_runs_v1 (runs/available? _request) :ai_edit_access (runs/access-role _request) :ai_edit_online (runs/online? _request) :ai_edit_pi_model (when (runs/online? _request) (runs/pi-model)) :ai_edit_direct (and (not= "isolated" (runs/deployment)) (runs/online? _request)) :work_sessions true :pid_independent_routes true :standalone_text true :boundary_description true :pid_signal_details true :pfd_control_objects true :equipment_control_anchor true :unit_symbol_binding true :stream_badge_position true :t101_overlay_evidence true :annotation_ai_proposal true :bulk_ai_proposal true :bulk_translate_ai true :branch_unit_positions true :branch_field_edits true :branch_boundary_edits true :branch_unit_edits true :branch_unit_removal true :branch_unit_ports true :branch_unit_design true :branch_drawing_rules true :equipment_design_rule true :branch_ai_label true :branch_ai_tag true :formal_branch_model true :branch_ai_proposal true   :symbol_ai_proposal true  :pid_line_fields true :pid_utilities true :pid_utility_pipes true :pid_utility_controls true :pid_relief_candidates true :dwg_export true}}))
      (response/content-type "application/json; charset=utf-8")
      (response/header "Cache-Control" "no-store")))

(defn- index
  "返回 P0 工作台首页。"
  [_request]
  (-> (response/resource-response "public/index.html")
      (response/header "Cache-Control" "no-store")))

(defn- knowledge-request [db request]
  (api/execute
   #(let [id (get-in request [:path-params :entry])
          data (cond
                 (= :post (:request-method request)) (library/revise! db id (api/body-json request))
                 id (library/history (:datasource db) id)
                 :else {:version (:version library/pack) :entries (library/catalog (:datasource db)) :atlas (reviews/atlas (:datasource db))})]
      (-> (api/json-response 200 data)
          (response/header "Cache-Control" "no-store")))))

(defn handler
  "构建 HTTP 路由；database 可注入以便隔离测试。"
  ([] (handler nil nil))
  ([database] (handler database nil))
  ([database adapter]
   (let [adapter (or adapter (cad/->UnavailableAdapter))]
     (-> (ring/ring-handler
        (ring/router
         [["/" {:get index}]
          ["/api/knowledge" {:get (partial knowledge-request database)}]
          ["/api/knowledge/:entry" {:get (partial knowledge-request database) :post (partial knowledge-request database)}]
          ["/api/health" {:get health}] ["/api/pfd/layout-review" {:post pfd-layout/review}]
          ["/api/sessions" {:get (partial session/list-all database) :post (partial session/save-material database true)}]
          ["/api/sessions/:session" {:get (partial session/get-one database)}]
          ["/api/sessions/:session/materials" {:post (partial session/save-material database false)}]
          ["/api/sessions/:session/reference" {:post (partial ai-proposal/discuss-materials database)}]
          ["/api/sessions/:session/chat" {:post (partial session/append-chat database)}]
          ["/api/sessions/:session/files/:file" {:get (partial session/download database)}]
          ["/api/sessions/:session/drawings" {:get (partial session/list-drawings database)}]
          ["/api/drawing-book/validate" {:post api/validate-drawing-book}]
          ["/api/pfd/branch-candidate-check" {:post api/check-branch-candidate}]
          ["/api/pfd/branch-edit-preview" {:post api/preview-branch-edit}]
          ["/api/ai/status" {:get ai-proposal/status}]
          ["/api/ai/pi-access" {:post runs/pair}]
          ["/api/ai/edit-runs" {:post (partial runs/handle database "start")}]
          ["/api/ai/edit-runs/:run" {:get (partial runs/handle database "read")}]
          ["/api/ai/edit-runs/:run/:op" {:post (fn [request] (runs/handle database (get-in request [:path-params :op]) request))}]
          ["/api/ai/edit-actions" {:post ai-proposal/classify-edits}]
          ["/api/ai/proposal" {:post (partial ai-proposal/propose database)}]
          ["/api/ai/annotation-proposal" {:post ai-annotation/propose}]
          ["/api/ai/bulk-proposal" {:post ai-bulk/propose}]
          ["/api/ai/symbol-proposal" {:post ai-symbol/propose}]
          ["/api/cad/capabilities" {:get (partial api/cad-capabilities adapter)}]
          ["/api/cad/jobs" {:post (partial api/cad-job adapter)}]
          ["/api/plot/preview" {:post (partial dxf/preview-book database)}]
          ["/api/dxf/export" {:post (partial dxf/export-dxf database)}]
          ["/api/dwg/export" {:post (partial dxf/export-dwg database)}]
          ["/api/dxf/inspect" {:post (partial dxf/inspect-dxf database)}]
          ["/api/dxf/apply" {:post (partial dxf/apply-dxf database)}]
          ["/api/dxf/reviews/:id/:version" {:get (partial dxf/get-review database)}]
          ["/api/drawings/:id/versions/:version/sheets/:sheet-id/branch-upgrade-preview" {:get (partial api/branch-upgrade-preview database)}]
          ["/api/drawings/:id/versions/:version/branch-book-upgrade-preview" {:get (partial api/branch-book-upgrade-preview database)}]
          ["/api/drawings/:id/versions/:version/branch-draft-replay" {:post (partial api/replay-branch-draft database)}]
          ["/api/drawings/:id/versions/:version/branch-drafts" {:post (partial api/create-branch-draft database)}]
          ["/api/drawings/:id/branch-drafts" {:get (partial api/list-branch-drafts database)}]
          ["/api/drawings/:id/branch-drafts/:draft-id/experimental-commit" {:post (partial api/experimental-commit-branch database)}]
          ["/api/drawings/:id/experimental-branch-geometry" {:post (partial api/experimental-save-branch-geometry database)}]
          ["/api/drawings/:id/branch-drafts/:draft-id/stream-history" {:get (partial api/branch-draft-stream-history database)}]
          ["/api/drawings/:id/branch-drafts/:draft-id/tables-preview" {:get (partial tables/get-branch-preview-tables database)}]
          ["/api/drawings/:id/branch-drafts/:draft-id/tables-preview.xlsx" {:get (partial tables/get-branch-preview-xlsx database)}]
          ["/api/drawings/:id/branch-drafts/:draft-id/tables-preview/:table/csv" {:get (partial tables/get-branch-preview-csv database)}]
          ["/api/drawings/:id/branch-drafts/:draft-id/impact" {:get (partial api/branch-draft-impact database)}]
          ["/api/drawings/:id/branch-drafts/:draft-id/application-preview" {:get (partial api/branch-draft-application-preview database)}]
          ["/api/drawings/:id/branch-drafts/:draft-id/application-preview/pages/:page-id" {:get (partial api/branch-draft-application-page-preview database)}]
          ["/api/drawings/:id/branch-drafts/:draft-id" {:get (partial api/get-branch-draft database)}]
          ["/api/drawings/:id/versions/:version/model-migration-preview" {:get (partial api/model-migration-preview database)}]
          ["/api/drawings/:id/versions/:version/model-migration-draft" {:post (partial api/model-migration-draft database)}]
          ["/api/drawings/:id/versions/:version/model-migration-plans" {:post (partial api/create-model-migration-plan database)}]
          ["/api/drawings/:id/model-migration-plans" {:get (partial api/list-model-migration-plans database)}]
          ["/api/drawings/:id/versions/:version/model-migration-commit" {:post (partial api/commit-model-migration database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/reimport-file-preview" {:post (partial api/preview-reimport-file database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/reimports" {:post (partial api/commit-reimport database)}]
          ["/api/drawings/:id/versions/:version/reimport-evidence/:offset" {:get (partial api/reimport-evidence-page database)}]
          ["/api/drawings/:id/versions/:version/reimport-exclusions/:offset" {:get (partial api/reimport-exclusions-page database)}]
          ["/api/drawings/:id/versions/:version/reimport-source" {:get (partial api/reimport-source-download database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/preview" {:post (partial api/preview-shared-model-update database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/updates" {:post (partial api/apply-shared-model-update database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/reconnection-preview" {:post (partial api/preview-shared-reconnection database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/reconnections" {:post (partial api/apply-shared-reconnection database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/unit-addition-preview" {:post (partial api/preview-shared-unit-addition database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/unit-additions" {:post (partial api/apply-shared-unit-addition database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/unit-removal-preview" {:post (partial api/preview-shared-unit-removal database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/unit-removals" {:post (partial api/apply-shared-unit-removal database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/port-change-preview" {:post (partial api/preview-shared-port-change database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/port-changes" {:post (partial api/apply-shared-port-change database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/stream-change-preview" {:post (partial api/preview-shared-stream-change database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/stream-changes" {:post (partial api/apply-shared-stream-change database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/port-geometry-preview" {:post (partial api/preview-shared-port-geometry database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/port-geometries" {:post (partial api/apply-shared-port-geometry database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/unit-type-preview" {:post (partial api/preview-shared-unit-type database)}]
          ["/api/drawings/:id/versions/:version/shared-models/:model-id/unit-types" {:post (partial api/apply-shared-unit-type database)}]
          ["/api/drawings/:id/versions/:version/shared-pages" {:post (partial api/add-shared-page database)}]
          ["/api/drawings/:id/versions/:version/shared-pages/remove" {:post (partial api/remove-shared-page database)}]
          ["/api/drawings/:id/versions/:version/input-sources/:page-id" {:get (partial api/input-source-evidence database)
                                                                           :post (partial api/archive-input-source database)}]
          ["/api/drawings/:id/versions/:version/input-sources/:page-id/file" {:get (partial api/input-source-download database)}]
          ["/api/drawings/:id/versions/:version/t101-overlays/:page-id/:digest" {:get (partial api/t101-overlay-evidence database)
                                                                                   :post (partial api/archive-t101-overlay database)}]
          ["/api/drawings/:id/versions/:version/t101-overlays/:page-id/:digest/file" {:get (partial api/t101-overlay-download database)}]
          ["/api/drawings/:id/versions/:version/template-book" {:get (partial api/template-book database)}]
          ["/api/drawings/:id/versions/:version/design-review.xlsx" {:get (partial api/review-workbook database) :post (partial api/review-workbook database)}]
          ["/api/drawings/:id/versions/:version/design-review" {:get (partial api/design-review database) :post (partial api/design-review database)}]
          ["/api/drawings/:id/versions/:version/basis" {:get (partial api/drawing-evidence database)}]
          ["/api/drawings/:id/versions/:version/basis/checked" {:get (partial api/checked-drawing-evidence database)}]
          ["/api/drawings/:id/versions/:version/pid-candidates" {:get (partial pid/suggest database)}]
          ["/api/drawings/:id/versions/:version/tables" {:get (partial tables/get-tables database)}]
          ["/api/drawings/:id/versions/:version/book-tables" {:get (partial tables/get-book-tables database)}]
          ["/api/drawings/:id/versions/:version/book-tables/:table/csv" {:get (partial tables/get-book-csv database)}]
          ["/api/drawings/:id/versions/:version/tables.xlsx" {:get (partial tables/get-xlsx database)}]
          ["/api/drawings/:id/versions/:version/book-tables.xlsx" {:get (partial tables/get-book-xlsx database)}]
          ["/api/drawings/:id/versions/:version/tables/:table/csv" {:get (partial tables/get-csv database)}]
          ["/api/assets/:kind" {:get (partial api/list-assets database)
                                :post (partial api/create-asset database)}]
          ["/api/assets/:kind/:id" {:get (partial api/read-version database)}]
          ["/api/assets/:kind/:id/versions" {:get (partial api/list-versions database)
                                              :post (partial api/save-version database)}]
          ["/api/assets/:kind/:id/versions/:version" {:get (partial api/read-version database)}]
          ["/api/assets/:kind/:id/restore" {:post (partial api/restore-version database)}]])
        (ring/create-default-handler))
       (wrap-resource "public")))))

(defmethod ig/init-key :aspen-to-pid.web/handler
  [_ {:keys [database adapter]}]
  (handler database adapter))
