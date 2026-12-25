param(
    [Parameter(Mandatory = $true)] [string] $GitHubUser,
    [Parameter(Mandatory = $true)] [string] $Token,
    [string] $RepoName = 'stockview',
    [string] $Description = 'IntelliJ IDEA 股票行情插件：A股 / 港股 / 北交所实时行情，秒级刷新，双源容错。',
    [switch] $NoMarketplace,
    [string] $MarketplaceUploadToken
)

# 需要先在插件目录里执行过：.\gradlew.bat buildPlugin
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$root = Split-Path -Parent $PSScriptRoot
if (-not $root) { $root = (Get-Location).Path }
$version = ((Select-String -Path (Join-Path $root 'gradle.properties') -Pattern '^pluginVersion\s*=\s*(.+)$').Matches[0].Groups[1].Value).Trim()
$tag = "v$version"
$zipName = "stockview-$version.zip"
$zip = Join-Path $root "build\dist\$zipName"
if (-not (Test-Path $zip)) { throw "找不到构建产物：$zip（先跑 .\gradlew.bat buildPlugin）" }

$headers = @{
    Authorization = "Bearer $Token"
    Accept        = 'application/vnd.github+json'
    'X-GitHub-Api-Version' = '2022-11-28'
    'User-Agent'  = 'StockView-Publisher'
}

function Invoke-Gh($method, $url, $body) {
    $params = @{ Uri = $url; Headers = $headers; Method = $method }
    if ($body) {
        $params.Body = ($body | ConvertTo-Json -Depth 8)
        $params.ContentType = 'application/json'
    }
    try {
        return Invoke-RestMethod @params
    } catch {
        $detail = $_.ErrorDetails.Message
        throw "GitHub API $method $url 失败：$detail"
    }
}

Write-Host "== 1/6 创建仓库 $GitHubUser/$RepoName =="
$repoBody = @{
    name        = $RepoName
    description = $Description
    private     = $false
    has_issues  = $true
    has_wiki    = $false
    auto_init   = $false
}
try {
    $repo = Invoke-Gh 'POST' 'https://api.github.com/user/repos' $repoBody
    Write-Host "   已创建：$($repo.html_url)"
} catch {
    if ($_.Exception.Message -match 'already exists|已存在') {
        Write-Host "   仓库已存在，直接使用"
        $repo = Invoke-Gh 'GET' "https://api.github.com/repos/$GitHubUser/$RepoName" $null
    } else { throw }
}

Write-Host "== 2/6 设置远端并推送 =="
Push-Location $root
try {
    & git remote remove origin 2>$null
    & git remote add origin "https://github.com/$GitHubUser/$RepoName.git"
    & git push -u origin main
    if ($LASTEXITCODE -ne 0) { throw 'git push 失败' }
} finally { Pop-Location }

Write-Host "== 3/6 打标签并推送 =="
Push-Location $root
try {
    & git tag -f $tag -m "StockView $tag"
    & git push origin $tag --force
    if ($LASTEXITCODE -ne 0) { throw 'git push tag 失败' }
} finally { Pop-Location }

Write-Host "== 4/6 创建 Release 并挂载插件包 =="
$releaseBody = @{
    tag_name         = $tag
    name             = "StockView $tag"
    body             = @"
A股 / 港股 / 北交所实时行情插件，秒级刷新，双源自动容错。

**安装**：IDEA → Settings → Plugins → ⚙ → Install Plugin from Disk → 下载 $zipName

**要求**：IntelliJ IDEA 2022.3+（Community / 均可），JDK 17
"@
    draft            = $false
    prerelease       = $false
}
$release = Invoke-Gh 'POST' "https://api.github.com/repos/$GitHubUser/$RepoName/releases" $releaseBody
$uploadUrl = $release.upload_url -replace '\{.*\}$', ''

Write-Host "   上传 zip 到 Release ..."
$uploadUri = "$uploadUrl?name=$zipName"
$uploadParams = @{
    Uri         = $uploadUri
    Headers     = @{ Authorization = "Bearer $Token"; 'User-Agent' = 'StockView-Publisher' }
    Method      = 'POST'
    ContentType = 'application/octet-stream'
    InFile      = $zip
}
Invoke-RestMethod @uploadParams | Out-Null
Write-Host "   Release 完成：$($release.html_url)"

if (-not $NoMarketplace) {
    if (-not $MarketplaceUploadToken) {
        Write-Host ""
        Write-Host "== 5/6 Marketplace 需要 upload token，已跳过 =="
        Write-Host "   拿到 token 后重跑本脚本并加 -MarketplaceUploadToken <token>"
    } else {
        Write-Host "== 5/6 上传到 JetBrains Marketplace =="
        $mbUri = 'https://plugins.jetbrains.com/plugin/uploadPlugin'
        $mbParams = @{
            Uri         = $mbUri
            Method      = 'POST'
            ContentType = 'multipart/form-data'
            Form        = @{
                plugin    = Get-Item $zip
                channel   = ''
                token     = $MarketplaceUploadToken
            }
        }
        $mbResp = Invoke-RestMethod @mbParams
        Write-Host "   Marketplace 已受理：$($mbResp | ConvertTo-Json -Compress)"
    }
}

Write-Host ""
Write-Host "== 完成 =="
Write-Host "仓库：https://github.com/$GitHubUser/$RepoName"
Write-Host "Releases：https://github.com/$GitHubUser/$RepoName/releases"
