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

### 开发文档

- [开发计划与现场修改练习](docs/development-plan.md)
- [Ozon 套图参考分析与样本核对](docs/ozon-reference-analysis.md)
- [仓库开发约定](AGENTS.md)
- [.env.example](.env.example) 列出后续服务端模型接入使用的环境变量。当前健康检查无需凭证。
