# Ozon-Agent
面向 Ozon 的俄语商品套图生成 Agent。结合 1688 商品图文与选定 SKU，提炼有事实依据的卖点，规划俄语文案并生成整套商品图。基于 Spring Boot、Spring AI 和 Vue 3。

## 本地启动

工作台支持导入 1688 插件采集文件并核对 SKU 原图。环境为 Java 21、Maven 3.9、Node 24 和 npm 11。两个终端均从仓库根目录开始。

后端终端运行

```powershell
cd backend
mvn spring-boot:run
```

前端终端运行

```powershell
cd frontend
npm ci
npm run dev
```

打开 Vite 打印的地址。页面通过开发代理访问后端 8080 端口的 `GET /api/health`，成功时显示“后端已连接”。后端打包命令为 `mvn package`，前端构建命令为 `npm run build`，分别在对应子目录执行。

## 开发资料

### 演示商品导入

打开工作台，在“导入 1688 采集文件”中选择 [高脚杯样本](samples/input/1071583053634.json)。页面列出 11 个规格，初始为空选。分别选择圣诞花环款和黑礼盒套装，核对右侧显示的名称、SKU ID 和原图。图片由浏览器从采集记录中的链接加载；链接失效时页面保留款式信息并提示预览失败。

后端通过 `POST /api/imports` 接收 multipart 字段 `file`，返回导入 ID、商品摘要和规格列表。启动于 backend 目录时，原始文件保存在 `backend/runs/imports/{importId}/source.json`。修改 SKU 映射从 ProductImportService.parse 入手，在 backend 运行 `mvn verify` 验证全部样本规格。

### 保存选定 SKU 的素材

导入文件并选款后，点击“保存规格原图到本地”。后端按导入快照重新定位该 SKU，下载并解码原图，记录原始字段位置、采集链接、下载链接、实际像素及 SHA-256。成功后点击“查看已保存的原图”即可通过本地服务预览。重复保存同一导入中的同款会复用现有素材。若高清源下载失败，工作台保留错误信息供重试。

接口为 `POST /api/imports/{importId}/skus/{skuId}/asset`（准备）和同路径的 `GET`（读取图片）。素材保存在运行目录的 `imports/{importId}/assets/{skuId的SHA-256}/` 下，`image` 为原始字节，`source.json` 为来源记录。当前支持阿里 CDN 的 HTTPS JPEG、PNG 规格图，单图上限 16 MiB、2400 万像素。

### 准备 SKU 素材包

选定规格后点击“准备 SKU 素材包”。后端保存对应规格原图，并从 `images` 和 `detailImages` 提取候选。页面中与任一已知规格图匹配的地址会从候选中排除，同图的已知缩略图与原图地址按一张处理。其他图片保留为待核对候选，可按采集字段打开本地原图。准备失败的图片显示具体原因，点击“重试未获取的图片”时复用已保存文件。

- `POST /api/imports/{importId}/skus/{skuId}/material-bundle` 下载素材并保存清单，同路径 `GET` 读取最近一次保存的清单。
- `GET /api/imports/{importId}/skus/{skuId}/material-bundle/{materialId}` 打开清单中的本地候选图。
- 每个 SKU 的清单保存在运行目录的 `imports/{importId}/material-bundles/{skuId的SHA-256}/manifest.json`。同次导入的成功候选图片及来源记录保存在 `imports/{importId}/page-assets/{materialId}/`，切换规格时可复用文件。

### 提取商品事实

选款后，在「商品事实」区点击「提取文字事实」，可查看规格、组合项、页面属性和尺寸依据。规格名中的多轴尺寸及显式标称长度可以提取。规格缺少单位时，只有在页面本体尺寸字段能匹配该选项并找到一致单位，才会补齐单位。包装尺寸、适配尺寸和单位冲突不能替代本体尺寸。

准备素材包后点击「多模态分析」，后端通过 Spring AI 调用 NervGate。按项目根目录的 `.env.example` 配置本地 `.env`，或设置 `REASONING_BASE_URL`、`REASONING_API_KEY`、`REASONING_MODEL` 环境变量。默认示例模型为 `gpt-6.2-sol`。按当前 SKU 原图、连续详情图和其他页面图的顺序准备图片，只把缺少观察的图依次分批发送给模型。每批默认最多 4 张和 12 MiB 原始图片数据，张数上限可通过 `ozon.analysis.max-images-per-request`（1–12）调整。单张超出字节上限的候选图会计入未发送数。

每张图的独立观察保存在运行目录的 `analysis-cache/images/`。图片实际内容、媒体类型、模型服务与提示词相同时，即使切换 SKU 或改变图片在批次中的顺序，也能复用该图的观察。一次请求中断后，重新点击「多模态分析」会继续处理缺少观察的图。旧版按批次生成的报告仍可查看，首次新版分析会建立单图缓存。

视觉和规划请求在后端日志中按模型、图片数、耗时和异常类型诊断。页面分别提示连接问题和供应商 HTTP 错误。遇到 403 时，按供应商的错误码及响应头提示检查推理密钥、分组、模型权限或后端网络。日志保留可识别的供应商请求编号。

页面先显示文字事实及缓存命中项，随后每批成功落盘即更新已完成张数和视觉观察。同一张图的观察归在一组，组标题显示「复用结果」或「本轮识别」。每条观察标为「模型识别」，可打开原图定位。没有匹配当前规格的观察在图片组标为「仅供参考」。当前规格原图的观察自动用于规划，共用图按观察对象匹配规格。规格和套装组成以当前 SKU 的文字证据为依据。

`POST /api/imports/{importId}/skus/{skuId}/analysis` 提取文字事实，附加 `?vision=true` 可同步读取视觉报告。工作台使用 `POST /api/imports/{importId}/skus/{skuId}/analysis/stream`，通过 SSE 读取分批结果。`GET /api/imports/{importId}/skus/{skuId}/analysis` 读取最近一次成功结果。完整报告保存在运行目录的 `imports/{importId}/analysis/{skuId的SHA-256}/facts.json`。文字提取可独立运行，重读已有报告可以沿用已缓存的模型观察。

### 生成俄语套图计划

选择 SKU，准备素材包并完成一次商品事实提取。在工作台的「套图规划」区点击「生成套图计划」。计划给出逐张目标、构图、参考素材和俄语文案。展开文案下的「来源」可查看当时引用的 1688 字段或图片位置。未安排的图型会说明原因，例如花环高脚杯的本体尺寸缺失。

规划复用 `REASONING_*` 推理配置。模型先交代主图、细节、卖点、功能、尺寸和场景六类表达目标的去向，再决定实际图数、顺序和画面构图。允许自定义图型、无字摄影和组合图，工作台标出一张图兼顾的目标。Java 校验当前 SKU、素材、事实引用和文案中的参数。规格名中明确的标称长度可用文字呈现。图片里的尺寸归属于当前款且原图有标注时，可按测量对象分别用于规划。明确的量取端点才用于测量线。解析、校验或图型覆盖说明有遗漏时共用一次自动修正机会；已有可执行草稿但修正仍未交代的目标会在工作台显示。

重新打开已保存的事实报告，会按当前规则核对规格文字和缓存中的原图观察。已有视觉结果和分批进度可以继续复用，重新规划只调用文本推理。

`POST /api/imports/{importId}/skus/{skuId}/plan` 生成并保存计划，同路径 `GET` 读取最近一次成功结果。运行目录下的 `imports/{importId}/planning/{skuId的SHA-256}/plan.json` 保存计划和实际用到的事实快照。解析器接受常见的代码围栏包装和列表的单对象写法。可选省略说明只保留格式完整、和正式计划一致的条目。已确认尺寸统一为俄语标注，可放在任意图型。材质牌号和套装件数按各自引用的事实校验。重新生成失败时仍可查看已有计划。

[圣诞花环高脚杯历史规划样例](samples/planning/1071583053634-6121371301263.plan.json) 来自真实的 `gpt-6.2-sol` 推理，保留升级前的图型取舍及对应 1688 证据。

### 生成套图并查看成图

在工作台打开已规划的 SKU，进入「套图生成」，可以逐张生成或选择「生成或继续整套」。服务端使用 Spring AI 渲染 [`image-final.st`](backend/src/main/resources/prompts/image-final.st)，将模型的构图构想、引用证据和实际文案传给图像模型，并附上当前 SKU 的参考素材。每张图首次生成提交一次请求，图像模型在一次调用中完成布局、文案和标注。生图使用 `.env` 中的 `IMAGE_BASE_URL`、`IMAGE_API_KEY` 和 `IMAGE_MODEL`。

每次生图先保存实际提示词和幂等键。`IMAGE_READ_TIMEOUT_SECONDS` 配置本地等待生图接口响应的秒数，默认 150 秒。超时后供应商仍可能继续处理，工作台会按显示的倒计时自动查询原操作并更新成图。重新打开规格时会恢复等待，整套处理可继续提交其余尚未开始的图。`GET /api/imports/{importId}/skus/{skuId}/generation` 可读取整套进度。运行目录下的 `imports/{importId}/generation/{skuId的SHA-256}/{计划摘要}/{imageId}/model-final` 保存首次生成的状态、参考图、供应商原始图片与可下载的 PNG。后端检查解码和 3:4 竖版比例，保留模型返回的像素尺寸。旧版排版可按原记录恢复。

已生成、生成失败和需核查的图片都可以点击「重新生成」，复用该图的计划和素材并提交一次新的生图请求。新版保存在该图的 `revisions/{revisionId}` 目录，等待期间或新版失败后仍可查看上次成功的成图。新版成功后也可以下载上一版。单图入口为 `POST /api/imports/{importId}/skus/{skuId}/generation/{imageId}/regenerate`，同一新版操作编号的重复请求复用原操作。

查询原操作连续五分钟得到 HTTP 404 时暂停自动查询。查询鉴权失败也会暂停，便于核对是否沿用了提交时的密钥。工作台显示「原操作待确认」，可以再次用原编号查询。404 无法确认任务是否受理或计费，这两种情况都只查询原操作，不重复提交生图。

规划和首次成图检查已有视觉报告里的水印线索，经标记的规格原图需要换用干净的同款图。模型成图中的俄语、尺寸、商品一致性与水印须单独核对。红民坐垫样例保留了上一版排版的五张成图、原图坐标和对应事实。 [红民坐垫历史套图与验收记录](samples/outputs/872933703969-6091862192099/review.md)

### 开发文档

- [开发计划与现场修改练习](docs/development-plan.md)
- [Ozon 套图参考分析与样本核对](docs/ozon-reference-analysis.md)
- [仓库开发约定](AGENTS.md)
- [.env.example](.env.example) 列出服务端推理与生图配置。
