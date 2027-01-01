# Microsoft Store 上架与打包注意事项

> 最后更新：2026-07-31 · 适用于 Wanshuang Launcher 3.0.0

---

## 一、商店基本信息（已在 package.json 配置）

| 项目 | 值 |
|------|-----|
| Publisher ID | `CN=9E30587C-5F82-4CAF-ADF8-333E505BBEDA` |
| Publisher Display Name | 晚霜工作室 |
| Identity Name | `9E30587C5F824CAFADF8333E505BBEDA.WanshuangLauncher` |
| Application ID | `WanshuangLauncher` |
| 显示名称 | Wanshuang Launcher |
| 格式 | **MSIX**（微软商店 2023 年后只接受 MSIX，不接受旧 .appx） |
| 目标平台 | Windows 10 1809+ (Desktop Bridge, runFullTrust) |

> ⚠️ Identity Name 中的 Publisher 部分**不能带连字符**（`9E30587C...` 去掉 `-`），这是 MSIX 清单的硬性限制。AUMID（`app.setAppUserModelId`）在打包版中与此 Identity Name 一致，main.js 已处理。

---

## 二、构建环境（重要！）

**项目必须放在纯 ASCII 路径下构建**（如 `D:\minecraft-launcher`），否则签名会失败。
原路径 `C:\Users\Admin（无密码）\...` 含中文全角括号，会让旧版 signtool 解析路径出错。

### 构建命令

```powershell
cd D:\minecraft-launcher
powershell -ExecutionPolicy Bypass -File build-appx.ps1
```

产物：`dist\Wanshuang Launcher 3.0.0.msix`（约 170MB）

### 依赖的外部工具（必须新版，10.0.26100）

| 工具 | 位置 | 用途 |
|------|------|------|
| makeappx.exe | Windows SDK 10.0.26100 bin\x64 | 打包 MSIX |
| signtool.exe | 同上 | 签名 |

> ⚠️ **不能使用 electron-builder 缓存中的旧版工具**（`%LOCALAPPDATA%\electron-builder\Cache\winCodeSign\winCodeSign-2.6.0\` 内置的是 10.0.17763 版）：
> - 旧版 signtool 对 MSIX 签名报 `Multiple signature support is not implemented for this filetype`（误判已签名）
> - 只替换 signtool.exe 本体不够，它还会加载同目录旧版 DLL（wintrust.dll、mssign32.dll、opcservices.dll、appxpackaging.dll、appxsip.dll），必须整套 DLL 一起换成新版
> - build-appx.ps1 已直接使用解压到 `%TEMP%\opencode\sdkbt\ext\bin\10.0.26100.0\x64` 的 SDK 工具，绕开 electron-builder 缓存

### 如果要在新机器上构建

1. 下载 nuget 包 `Microsoft.Windows.SDK.BuildTools`（10.0.26100+）
2. 解压到 `%TEMP%\opencode\sdkbt\ext\`，确认 `bin\10.0.26100.0\x64\makeappx.exe` 和 `signtool.exe` 存在
3. 保证 `build\cert.pfx` 存在（见下）

---

## 三、签名

### 本地测试证书（build/cert.pfx）

已生成的自签名证书：
- 主题：`CN=9E30587C-5F82-4CAF-ADF8-333E505BBEDA`
- 密码：`wsl@2026`（在 build-appx.ps1 中 `$certPwd` 变量）
- 有效期：3 年（至 2029-07-31）

重新生成方法：
```powershell
$cert = New-SelfSignedCertificate -Type CodeSigningCert -Subject "CN=9E30587C-5F82-4CAF-ADF8-333E505BBEDA" -KeyUsage DigitalSignature -CertStoreLocation Cert:\CurrentUser\My -NotAfter (Get-Date).AddYears(3)
Export-PfxCertificate -Cert $cert -FilePath build\cert.pfx -Password (ConvertTo-SecureString "wsl@2026" -Force -AsPlainText)
```

> ⚠️ 证书主题 CN 必须与 Publisher 一致，否则 MSIX 安装时报 `0x800B0100` 签名不匹配。

### 上传商店

- 上传**已签名**的 .msix 即可。微软在商店发布时用商店证书重新签名，不需要购买商业证书
- 自签名证书的"不受信任"警告是正常的（验证命令 `signtool verify` 会报 root 未信任，这是预期行为）

---

## 四、MSIX 沙箱注意事项（重要！）

MSIX 打包后应用运行在**容器环境**，与普通 exe 不同：

1. **外部进程**（`media-session.exe`、`terracotta.exe`）通过 `extraResources` 打包，位于 `process.resourcesPath` 下，**可正常 spawn**（清单已声明 `runFullTrust` 桌面桥权限）
2. 应用写文件**只能写到** `app.getPath('userData')`（实际是 `%LOCALAPPDATA%\Packages\<IdentityName>\LocalCache\...`），不要尝试写安装目录（只读）
3. `%APPDATA%\.minecraft`（Minecraft 数据目录）在桌面桥模式下**仍然可访问**（runFullTrust 全权限），但建议测试验证
4. 启动器更新：商店版**不能自更新**（MSIX 只读），更新需通过商店发布新版本
5. 开发者模式安装测试：
   ```powershell
   Add-AppxPackage "dist\Wanshuang Launcher 3.0.0.msix"
   ```
   （需要先安装自签名证书到"受信任的根证书颁发机构"，或在开发者模式下安装）

---

## 五、Partner Center 提交清单

### 必填项

- [ ] 上传 `Wanshuang Launcher 3.0.0.msix`
- [ ] **隐私政策 URL**（必填，没有会被拒审）——建议用 GitHub Pages 免费托管
- [ ] 商店截图（至少 1 张，建议 4 张，1280x800 或更大）
- [ ] 应用描述（中英文）
- [ ] 分类选择（建议：游戏 > 其他 或 工具 > 其他）
- [ ] 年龄评级问卷

### 建议准备

- 应用 Logo 需满足商店要求（当前 build/appx/Assets 下的 5 张已生成，但建议做 300x300 的高清版 StoreLogo）
- 首次审核一般 1-3 个工作日，被拒通常因为：隐私政策缺失、截图不清晰、描述与功能不符

### 已知风险

- 商店审核可能问询 Minecraft 相关商标（建议描述中注明"非官方 Minecraft 启动器"或类似免责声明）
- 若审核拒绝，按拒绝原因修改后重新提交，一般 1-2 次可过

---

## 六、版本更新流程

1. 修改 `package.json` 的 `version`（如 3.1.0）
2. 修改 `build\appx\AppxManifest.xml` 的 `<Identity Version="3.1.0.0" />`（四段格式，前三位对齐 package.json）
3. 修改 build-appx.ps1 输出文件名（或改为读取 package.json 版本）
4. 重新运行 `build-appx.ps1`
5. Partner Center 创建新提交，上传新 .msix

---

## 七、常见错误速查

| 错误 | 原因 | 解决 |
|------|------|------|
| `Multiple signature support is not implemented` | 旧版 signtool/DLL | 用 SDK 10.0.26100 工具，见第二节 |
| `0x80080204` 包格式无效 | 清单或图标缺失 | 检查 build/appx 模板文件完整 |
| `0x800B0100` 证书不匹配 | 证书 CN ≠ Publisher | 重新生成匹配证书 |
| 安装时提示需要开发者模式 | 未启用旁加载 | 设置 > 开发者选项 > 启用旁加载 |
| 商店上传提示"不是有效 MSIX" | 用了旧 .appx 打包器 | 用新版 makeappx 重新打包 |
| 应用内写文件失败 | 沙箱权限 | 改用 userData 路径 |

---

## 八、文件清单

```
D:\minecraft-launcher\
├── build-appx.ps1          # MSIX 构建脚本（唯一入口）
├── build\
│   ├── cert.pfx            # 本地签名证书（勿提交到 git）
│   └── appx\
│       ├── AppxManifest.xml # MSIX 清单模板（改版本号在这里）
│       └── Assets\          # 商店图标（StoreLogo 等 5 张）
└── dist\
    └── Wanshuang Launcher 3.0.0.msix   # 最终产物
```
