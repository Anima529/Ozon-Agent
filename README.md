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

选款后，在「商品事实」区点击「提取文字事实」，可看到规格原文、明确的组合项、页面材质和待核实尺寸。每条记录保留原始字段与证据。规格名里的长度会保留为证据线索，须确认测量对象后才可写入尺寸图。

准备素材包后点击「多模态分析」，后端通过 Spring AI 调用 NervGate。按项目根目录的 `.env.example` 配置本地 `.env`，或设置 `REASONING_BASE_URL`、`REASONING_API_KEY`、`REASONING_MODEL` 环境变量。默认示例模型为 `gpt-6.2-sol`。按当前 SKU 原图、连续详情图和其他页面图的顺序准备图片，只把缺少观察的图依次分批发送给模型。每批默认最多 4 张和 12 MiB 原始图片数据，张数上限可通过 `ozon.analysis.max-images-per-request`（1–12）调整。单张超出字节上限的候选图会计入未发送数。

每张图的独立观察保存在运行目录的 `analysis-cache/images/`。图片实际内容、媒体类型、模型服务与提示词相同时，即使切换 SKU 或改变图片在批次中的顺序，也能复用该图的观察。一次请求中断后，重新点击「多模态分析」会继续处理缺少观察的图。旧版按批次生成的报告仍可查看，首次新版分析会建立单图缓存。

视觉请求在后端日志中按模型、图片数、耗时和异常类型诊断。页面分别提示等待超时、无法建立连接、连接中断或供应商返回的 HTTP 状态。

页面先显示文字事实及缓存命中项，随后每批成功落盘即更新已完成张数和视觉观察。同一张图的观察归在一组，组标题显示「复用结果」或「本轮识别」。点击缩略图或图片名称可打开原图，每条观察保留对应的图中位置。共用页面图的观察仍需确认适用款式，规格和套装组成继续以当前 SKU 的文字证据为依据。

`POST /api/imports/{importId}/skus/{skuId}/analysis` 提取文字事实，附加 `?vision=true` 可同步读取视觉报告。工作台使用 `POST /api/imports/{importId}/skus/{skuId}/analysis/stream`，通过 SSE 读取分批结果。`GET /api/imports/{importId}/skus/{skuId}/analysis` 读取最近一次成功结果。完整报告保存在运行目录的 `imports/{importId}/analysis/{skuId的SHA-256}/facts.json`。模型输出的观察保留为待核实，供用户对照原图，文字提取可独立运行。

### 开发文档

- [开发计划与现场修改练习](docs/development-plan.md)
- [Ozon 套图参考分析与样本核对](docs/ozon-reference-analysis.md)
- [仓库开发约定](AGENTS.md)
- [.env.example](.env.example) 列出服务端推理与生图配置。
