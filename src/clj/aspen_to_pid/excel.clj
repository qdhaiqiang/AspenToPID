(ns aspen-to-pid.excel
  "将同一图纸版本的表格投影生成为可编辑 XLSX。"
  (:require [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream]
           [org.apache.poi.ss.usermodel BorderStyle FillPatternType HorizontalAlignment IndexedColors VerticalAlignment]
           [org.apache.poi.ss.util CellRangeAddress]
           [org.apache.poi.xssf.usermodel XSSFWorkbook]))

(defn- cell-style
  "创建可复用的标题、表头或内容样式。"
  [workbook kind]
  (let [style (.createCellStyle workbook) font (.createFont workbook)]
    (.setFontHeightInPoints font (short (if (= kind :title) 14 10)))
    (.setBold font (boolean (contains? #{:title :header} kind)))
    (when (= kind :header)
      (.setColor font (.getIndex IndexedColors/WHITE))
      (.setFillForegroundColor style (.getIndex IndexedColors/DARK_BLUE))
      (.setFillPattern style FillPatternType/SOLID_FOREGROUND))
    (.setFont style font)
    (when (contains? #{:body :header} kind)
      (.setBorderBottom style BorderStyle/THIN)
      (.setBorderTop style BorderStyle/THIN)
      (.setBorderLeft style BorderStyle/THIN)
      (.setBorderRight style BorderStyle/THIN)
      (.setBottomBorderColor style (.getIndex IndexedColors/GREY_25_PERCENT))
      (.setTopBorderColor style (.getIndex IndexedColors/GREY_25_PERCENT))
      (.setLeftBorderColor style (.getIndex IndexedColors/GREY_25_PERCENT))
      (.setRightBorderColor style (.getIndex IndexedColors/GREY_25_PERCENT)))
    (.setWrapText style true)
    (.setVerticalAlignment style VerticalAlignment/CENTER)
    (when (= kind :header) (.setAlignment style HorizontalAlignment/LEFT))
    style))

(defn- legal-string!
  "校验单元格字符串能完整写入 Excel，拒绝无效字符及过长内容。"
  [value]
  (let [text (str value)]
    (when (or (> (count text) 32767) (re-find #"[\x00-\x08\x0B\x0C\x0E-\x1F\uFFFE\uFFFF]" text))
      (throw (ex-info "表格内容包含 Excel 不支持的字符或超过单元格长度限制" {:error/code :invalid})))
    text))

(defn- excel-numeric-cell? [value]
  (when (number? value)
    (let [number (double value) magnitude (Math/abs number)]
      (when-not (Double/isFinite number)
        (throw (ex-info "表格数值不是有限数字" {:error/code :invalid})))
      (and (< magnitude 1.0e14)
           (or (zero? number) (>= magnitude 2.2251e-308))
           (<= (.precision (.stripTrailingZeros (bigdec value))) 15)))))

(defn- write-cell!
  "可安全计算的数值写入数值单元格；高精度或极小数以文本保留。"
  [row column value style]
  (let [cell (.createCell row (int column))]
    (.setCellStyle cell style)
    (if (excel-numeric-cell? value)
      (.setCellValue cell (double value))
      (.setCellValue cell (legal-string! (if (nil? value) "待定" value))))
    cell))

(defn- append-table!
  "将一个表格写入独立工作表并冻结表头。"
  [workbook styles {:keys [name title columns rows note]}]
  (let [sheet (.createSheet workbook name)
        title-row (.createRow sheet 0)
        note-row (.createRow sheet 1)
        header (.createRow sheet 3)
        last-column (dec (count columns))]
    (write-cell! title-row 0 title (:title styles))
    (write-cell! note-row 0 (or note "版本快照投影 · 未知项为待定 · 草稿须工程审核") (:body styles))
    (.addMergedRegion sheet (CellRangeAddress. 0 0 0 last-column))
    (.addMergedRegion sheet (CellRangeAddress. 1 1 0 last-column))
    (.setHeightInPoints title-row (float 24))
    (.setHeightInPoints note-row (float 23))
    (doseq [[index column] (map-indexed vector columns)]
      (write-cell! header index (:label column) (:header styles))
      (.setColumnWidth sheet (int index) (* 256 (if (contains? #{"inlet_streams" "outlet_streams" "from" "to" "mass_fractions" "note"} (:key column)) 32 20))))
    (doseq [[index row] (map-indexed vector rows)]
      (let [target (.createRow sheet (int (+ index 4)))]
        (doseq [[col column] (map-indexed vector columns)]
          (write-cell! target col (get row (:key column)) (:body styles)))))
    (.createFreezePane sheet 0 4)
    (.setAutobreaks sheet true)
    (.setFitToPage sheet true)
    (let [print-settings (.getPrintSetup sheet)]
      (.setLandscape print-settings true)
      (.setPaperSize print-settings org.apache.poi.ss.usermodel.PrintSetup/A3_PAPERSIZE)
      (.setFitWidth print-settings (short 1))
      (.setFitHeight print-settings (short 0)))
    (.setRepeatingRows sheet (CellRangeAddress/valueOf "1:4"))
    (.setAutoFilter sheet (CellRangeAddress. 3 (int (max 3 (+ 3 (count rows)))) 0 last-column))
    sheet))

(defn- add-metadata!
  "记录版本、来源和当前工作表范围，避免把草稿当成正式文件。"
  [workbook styles projection]
  (let [rows (cond
               (:draft_id projection)
               [["导出范围" "支路草稿预览，未修改正式图纸，未工程审核"]
                ["图纸 ID" (:drawing_id projection)] ["基准版本" (:version projection)]
                ["草稿 ID" (:draft_id projection)] ["草稿名称" (:draft_name projection)]
                ["案例 ID" (:case_id projection)] ["案例名称" (:case_title projection)]
                ["图页" (:sheet_title projection)] ["投影版本" (:projection_version projection)] ["组分精度" (:fraction_precision projection)] ["工作簿格式" "4"] ["Excel 数值类型" "超过 15 位有效数字、极小数或大数以文本保存；文本不能直接用于数值计算。"]
                ["P&ID 候选" "本草稿预览不包含 P&ID，不能据此判断是否存在候选"]
                ["使用说明" "支路草稿、图面与工艺尚需审核；未知值显示待定。"]]
               (:book? projection)
               [["图纸 ID" (:drawing_id projection)] ["图纸版本" (:version projection)]
                ["导出范围" "所选保存版本的全部图页"] ["图页数量" (:sheet_count projection)]
                ["投影版本" (:projection_version projection)] ["组分精度" (:fraction_precision projection)] ["工作簿格式" "4"] ["Excel 数值类型" "超过 15 位有效数字、极小数或大数以文本保存；文本不能直接用于数值计算。"]
                ["使用说明" "按图页分别列出设备与物流；同一对象在不同图页会重复出现，不能直接相加。未生成 P&ID 的图页须另行核对。"]]
               :else
               [["图纸 ID" (:drawing_id projection)] ["图纸版本" (:version projection)]
                ["案例 ID" (:case_id projection)] ["案例名称" (:case_title projection)]
                ["图页" (:sheet_title projection)] ["图页类型" (:sheet_kind projection)]
                ["数据来源" (get-in projection [:provenance "origin"])]
                ["模拟状态" (get-in projection [:simulation "run_status"])]
                ["投影版本" (:projection_version projection)] ["组分精度" (:fraction_precision projection)] ["工作簿格式" "4"] ["Excel 数值类型" "超过 15 位有效数字、极小数或大数以文本保存；文本不能直接用于数值计算。"]
                ["P&ID 候选" (if (:pid_generated projection) "当前图页已生成" "当前图页尚未生成")]
                ["使用说明" "此文件仅反映保存版本的当前图页。未知值显示待定；来源和工程内容须人工审核。"]])
        columns [{:key "field" :label "项目"} {:key "value" :label "内容"}]]
    (append-table! workbook styles {:name "版本信息" :title "图纸版本与数据说明" :columns columns
                                    :rows (mapv (fn [[field value]] {"field" field "value" value}) rows)})))

(defn workbook-bytes
  "从指定的不可变版本投影生成 Excel 文件，不读浏览器草稿。"
  [projection]
  (with-open [workbook (XSSFWorkbook.) out (ByteArrayOutputStream.)]
    (let [styles {:title (cell-style workbook :title) :header (cell-style workbook :header) :body (cell-style workbook :body)}]
      (add-metadata! workbook styles projection)
      (when (:book? projection) (append-table! workbook styles (merge {:name "图页清单" :title "图册图页清单"} (:pages projection))))
      (doseq [[key name title] (cond-> [[:equipment "设备表" "设备表"] [:streams "物流表" "物流表"]]
                                 (not (:draft_id projection)) (into [[:pid_valves "阀门候选" "P&ID 阀门候选表"]
                                                                    [:pid_instruments "仪表候选" "P&ID 仪表候选表"]
                                                                    [:pid_signals "信号关系草稿" "P&ID 信号关系草稿表"]]))]
        (append-table! workbook styles
                       (merge {:name name :title title}
                              (when (:book? projection) {:note "按图页分别列出；跨页重复对象未去重，未知项为待定。"})
                              (when (:draft_id projection) {:note "支路草稿预览，未修改正式图纸，未工程审核。"})
                              (when (and (contains? #{:pid_valves :pid_instruments :pid_signals} key) (not (:pid_generated projection)))
                                {:note (if (:book? projection) "所有图页均未生成 P&ID 候选；空表不代表无相关设计。" "当前图页尚未生成 P&ID 候选；空表不代表无相关设计。")})
                              (get projection key))))
      (.write workbook out)
      (.toByteArray out))))
