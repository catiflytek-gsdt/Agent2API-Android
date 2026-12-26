package com.agent2api.ui

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.SecureRandom

/**
 * 插件登录里声明的人机验证（`login.captcha.*`）：把桌面 iframe 版的验证码页面
 * 移植成 WebView：geetest（gt.js）、alicom4（ct4.js）与阿里云滑块（AliyunCaptcha.js）
 * 由第三方 CDN 加载，验证结果通过 JS 桥交回 Compose。
 */
sealed interface LoginCaptchaSpec {
    data class Geetest(
        val gt: String,
        val challenge: String,
        val success: Boolean,
        val newCaptcha: Boolean,
    ) : LoginCaptchaSpec

    data class Alicom4(val captchaId: String) : LoginCaptchaSpec

    data class Aliyun(
        val protocol: String,
        val prefix: String,
        val sceneId: String,
        val region: String,
    ) : LoginCaptchaSpec
}

private fun JsonObject.textOf(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

private fun JsonObject.textOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

/** 从 `login.interaction.v1` 的 `captcha` 声明解析；不认识的形状返回 null。 */
fun parseLoginCaptcha(value: Any?): LoginCaptchaSpec? {
    val obj = value as? JsonObject ?: return null
    return when (obj.textOf("engine")) {
        "aliyun" -> LoginCaptchaSpec.Aliyun(
            protocol = obj.textOrNull("protocol") ?: "v3",
            prefix = obj.textOf("prefix"),
            sceneId = obj.textOf("sceneId"),
            region = obj.textOf("region"),
        )
        "alicom4" -> LoginCaptchaSpec.Alicom4(obj.textOf("captchaId"))
        else -> LoginCaptchaSpec.Geetest(
            gt = obj.textOf("gt"),
            challenge = obj.textOf("challenge"),
            success = (obj["success"] as? JsonPrimitive)?.content == "true",
            newCaptcha = (obj["new_captcha"] as? JsonPrimitive)?.content == "true",
        )
    }
}

/** 验证码页骨架：结果/关闭/出错统一发回 [bridge]，不再用 iframe 的 parent.postMessage。 */
private const val FRAME_HEAD = """
<!doctype html>
<meta name="referrer" content="no-referrer">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<style>
html,body{margin:0;padding:0;width:100%;height:100%;background:transparent;
font-family:system-ui,sans-serif;color:#666}
#w{display:flex;align-items:center;justify-content:center;width:100%;height:100%;min-height:180px}
#msg{padding:16px;text-align:center;font-size:13px}
</style>
<div id="w"><div id="msg">正在加载人机验证组件…</div></div>
"""

private const val BRIDGE_BOOT = """
<script>
const send=(type,value)=>{try{window.A2ACaptcha.post(JSON.stringify({type:type,value:value==null?null:value}))}catch(e){}};
const fail=()=>{document.getElementById('msg').textContent='人机验证组件加载失败，请检查网络后重试';send('error')};
</script>
"""

private fun geetestPage(spec: LoginCaptchaSpec.Geetest, nonce: String): String = buildString {
    append(FRAME_HEAD)
    append("<script>const c=")
    append(
        Json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            buildJsonObject {
                put("gt", JsonPrimitive(spec.gt))
                put("challenge", JsonPrimitive(spec.challenge))
                put("success", JsonPrimitive(spec.success))
                put("new_captcha", JsonPrimitive(spec.newCaptcha))
                put("nonce", JsonPrimitive(nonce))
            },
        ).replace("<", "\\u003c"),
    )
    append(";</script>")
    append(BRIDGE_BOOT)
    append("<script src=\"https://static.geetest.com/static/tools/gt.js\" onerror=\"fail()\"></script>")
    append(
        """
<script>
const timeout=setTimeout(fail,35000);
const show=()=>{try{if(typeof widget.verify==='function')widget.verify();else widget.appendTo('#w')}catch(e){fail()}};
if(typeof initGeetest==='function'){
  initGeetest({gt:c.gt,challenge:c.challenge,offline:!c.success,new_captcha:c.new_captcha,product:'bind',width:'100%',https:true},function(value){
    widget=value;
    value.onReady(function(){clearTimeout(timeout);show()});
    value.onSuccess(function(){const raw=value.getValidate();if(!raw){fail();return}send('verified',raw)});
    value.onError(fail);
    value.onClose(function(){send('close')});
  });
}else{clearTimeout(timeout);fail()}
let widget=null;
</script>
""",
    )
}

private fun alicom4Page(spec: LoginCaptchaSpec.Alicom4, nonce: String): String = buildString {
    append(FRAME_HEAD)
    append("<script>const c=")
    append(
        Json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            buildJsonObject {
                put("id", JsonPrimitive(spec.captchaId))
                put("nonce", JsonPrimitive(nonce))
            },
        ).replace("<", "\\u003c"),
    )
    append(";</script>")
    append(BRIDGE_BOOT)
    append("<script src=\"https://static.alicaptcha.com/v4/ct4.js\" onerror=\"fail()\"></script>")
    append(
        """
<script>
const timeout=setTimeout(fail,35000);
let widget=null,ready=false;
const show=()=>{if(!widget||!ready)return;try{widget.reset();widget.showCaptcha()}catch(e){fail()}};
if(typeof initAlicom4==='function'){
  initAlicom4({captchaId:c.id,product:'bind',language:'zh',protocol:'https://',https:true,
    apiServers:['captcha.alicaptcha.com'],staticServers:['static.alicaptcha.com'],onError:fail},function(value){
    widget=value;
    value.onReady(function(){clearTimeout(timeout);ready=true;show()})
        .onSuccess(function(){
          const raw=value.getValidate();
          const keys=['lot_number','captcha_output','pass_token','gen_time'];
          if(!raw||keys.some(function(key){return raw[key]==null})){fail();return}
          const result={};for(const key of keys)result[key]=String(raw[key]);
          send('verified',result);
        })
        .onClose(function(){send('close')})
        .onError(fail);
  });
}else{clearTimeout(timeout);fail()}
</script>
""",
    )
}

private fun aliyunPage(spec: LoginCaptchaSpec.Aliyun, nonce: String): String = buildString {
    append(FRAME_HEAD)
    append(
        """
<style>
#el{position:relative;z-index:2147483000}
</style>
<div id="el"></div>
<button id="btn" type="button" tabindex="-1" aria-hidden="true" hidden></button>
""",
    )
    append("<script>const c=")
    append(
        Json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            buildJsonObject {
                put("protocol", JsonPrimitive(spec.protocol))
                put("prefix", JsonPrimitive(spec.prefix))
                put("sceneId", JsonPrimitive(spec.sceneId))
                put("region", JsonPrimitive(spec.region))
                put("nonce", JsonPrimitive(nonce))
            },
        ).replace("<", "\\u003c"),
    )
    append(";</script>")
    append(BRIDGE_BOOT)
    append(
        """
<script>
window.AliyunCaptchaConfig={region:c.region||'cn',prefix:c.prefix};
</script>
<script src="https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js" onerror="fail()"></script>
""",
    )
    append(
        """
<script>
const timeout=setTimeout(fail,40000);
let instance=null,ready=false;
const post=(param)=>{if(typeof param!=='string'||!param.trim()){fail();return}
  send('verified',{engine:'aliyun',param:param});};
const start=()=>{
  if(!ready)return;
  try{
    if(c.protocol==='v2'){
      const trigger=document.getElementById('btn');
      if(typeof trigger.click==='function')trigger.click();
      else if(typeof instance.startTracelessVerification==='function')instance.startTracelessVerification();
      else if(typeof instance.show==='function')instance.show();
      else fail();
    }else if(typeof instance.startTracelessVerification==='function')instance.startTracelessVerification();
    else if(typeof instance.show==='function')instance.show();
    else fail();
  }catch(e){fail()}
};
if(typeof initAliyunCaptcha==='function'){
  const options={
    SceneId:c.sceneId,mode:'popup',element:'#el',button:'#btn',language:'cn',showErrorTip:true,zIndex:2147483000,
    getInstance:function(inst){instance=inst;if(ready)return;ready=true;clearTimeout(timeout);
      document.getElementById('msg').textContent='请按提示完成滑块验证';setTimeout(start,2100);},
    onError:function(){fail()},
    onClose:function(reason){if(!reason||reason==='userDismiss')send('close')}
  };
  if(c.protocol==='v2'){
    options.slideStyle={width:320,height:40};
    options.captchaVerifyCallback=function(param){post(param);return{captchaResult:true,bizResult:true}};
    options.onBizResultCallback=function(){};
  }else{
    options.success=function(value){const param=typeof value==='string'?value:(value&&(value.captchaVerifyParam||value.verifyParam));post(param)};
  }
  try{initAliyunCaptcha(options)}catch(e){fail()}
}else{clearTimeout(timeout);fail()}
</script>
""",
    )
}

/** 与桌面 `plugin-captcha-frames.ts` 相同的页面结构，只是把 postMessage 换成 JS 桥。 */
fun captchaHtml(spec: LoginCaptchaSpec): String {
    val nonce = ByteArray(8).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    return when (spec) {
        is LoginCaptchaSpec.Geetest -> geetestPage(spec, nonce)
        is LoginCaptchaSpec.Alicom4 -> alicom4Page(spec, nonce)
        is LoginCaptchaSpec.Aliyun -> aliyunPage(spec, nonce)
    }
}

/** WebView ↔ Compose 的消息桥：`post` 收到 JSON `{type,value}`。 */
private class CaptchaBridge(
    private val onVerified: (String) -> Unit,
    private val onClose: () -> Unit,
    private val onError: () -> Unit,
) {
    @JavascriptInterface
    fun post(raw: String) {
        runCatching {
            val message = Json.parseToJsonElement(raw).jsonObject
            when (message["type"]?.jsonPrimitive?.content) {
                "verified" -> onVerified(message["value"].toString())
                "close" -> onClose()
                "error", null, "" -> onError()
            }
        }
    }
}

/** 渲染一次验证码；完成后 [onVerified] 收到结果对象（`captcha` 参数），取消/出错各自回调。 */
@Composable
fun LoginCaptchaView(
    spec: LoginCaptchaSpec,
    modifier: Modifier = Modifier,
    onVerified: (JsonObject) -> Unit,
    onClose: () -> Unit,
    onError: () -> Unit,
) {
    val html = remember(spec) { captchaHtml(spec) }
    AndroidView(
        modifier = modifier
            .fillMaxWidth()
            .height(240.dp),
        factory = { context ->
            WebView(context).apply {
                @SuppressLint("SetJavaScriptEnabled")
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                settings.mediaPlaybackRequiresUserGesture = false
                webViewClient = WebViewClient()
                addJavascriptInterface(
                    CaptchaBridge(
                        onVerified = { raw ->
                            runCatching { Json.parseToJsonElement(raw).jsonObject }
                                .getOrNull()
                                ?.let(onVerified)
                        },
                        onClose = onClose,
                        onError = onError,
                    ),
                    "A2ACaptcha",
                )
                loadDataWithBaseURL("https://captcha.local/", html, "text/html", "utf-8", null)
            }
        },
        update = { view ->
            if (view.tag != spec) {
                view.tag = spec
                view.loadDataWithBaseURL("https://captcha.local/", html, "text/html", "utf-8", null)
            }
        },
    )
}
