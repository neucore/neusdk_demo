package com.neucore.neulink.impl.cmd.cfg;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import androidx.annotation.RequiresApi;

import com.neucore.neulink.IResCallback;
import com.neucore.neulink.impl.ResCallback2Log;
import com.neucore.neulink.log.NeuLogUtils;
import com.neucore.neulink.NeulinkException;
import com.neucore.neulink.NeulinkConst;
import com.neucore.neulink.util.ContextHolder;
import com.neucore.neulink.util.DeviceUtils;
import com.neucore.neulink.util.FileUtils;
import com.neucore.neulink.util.NeuHttpHelper;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.Iterator;
import java.util.Map;
import java.util.Properties;

import cn.hutool.core.util.ObjectUtil;

/**
 * 全局配置上下文 —— 单例，管理 SDK 运行时所有开关和参数。
 *
 * <h3>配置文件位置</h3>
 * 构造时由 {@link DeviceUtils#getConfigPath(Context)} 决定根目录，最终落到：
 * <pre>  {root}/neucore/config/neuconfig.properties</pre>
 * 其中 {root} 根据 SD 卡挂载状态：已挂载 → /storage/emulated/0；
 * 未挂载 / Android 10+ Scoped Storage 不可写 → /data/data/{pkg}/cache。
 * <p>
 * 文件不存在时自动创建空文件，所以 SDK 首次启动就会生成这个文件。
 *
 * <h3>读取优先级（从高到低）</h3>
 * <ol>
 *   <li><b>系统环境变量</b>（{@link System#getenv()}）—— 优先级最高，同一 key 被覆盖时只取环境变量</li>
 *   <li><b>extConfig</b> —— 调用 {@link #update(String, String)} 或 {@link #setExtConfig(Properties)} 注入的内存配置，不落盘</li>
 *   <li><b>configs</b> —— neuconfig.properties 文件的磁盘内容，由 {@link #load()} 加载</li>
 *   <li><b>defaultConfig</b> —— {@link #loadDefault()} 加载的默认值（当前空实现）</li>
 *   <li><b>getConfig(key, defaultValue) 传入的默认值</b></li>
 * </ol>
 *
 * <h3>常量分组</h3>
 * <table border="1">
 *   <tr><th>分组</th><th>常量</th><th>说明</th></tr>
 *   <tr><td>MQTT 连接</td>
 *     <td>{@link #MQTT_SERVER}, {@link #MQTT_USERNAME}, {@link #MQTT_PASSWORD}, {@link #MQTT_CLIENT_ID},
 *         {@link #KEEP_ALIVE_INTERVAL}, {@link #CONNECT_TIMEOUT}, {@link #CLEAN_SESSION},
 *         {@link #SESSION_EXPIRY_INTERVAL}, {@link #AUTO_RECONNECT}, {@link #MAX_RECONNECT_DELAY},
 *         {@link #CONN_TIME_OUT}, {@link #READ_TIME_OUT}, {@link #EXECUTOR_SERVICE_TIMEOUT}</td>
 *     <td>MyMqttService 初始化 {@link org.eclipse.paho.mqttv5.client.MqttConnectionOptions} 时全部从这里取。</td>
 *   </tr>
 *   <tr><td>MQTT 行为</td>
 *     <td>{@link #MQTT_QOS}, {@link #MQTT_RETAINED}, {@link #TOPIC_MODE}, {@link #TOPIC_LONG}, {@link #TOPIC_SHORT},
 *         {@link #TOPIC_PARTITION}, {@link #BCST_ENABLE}</td>
 *     <td>topic 拼装、消息发布参数控制。</td>
 *   </tr>
 *   <tr><td>MQTT 上传通道</td>
 *     <td>{@link #UPLOAD_CHANNEL}, {@link #MQTT_CHANNEL}, {@link #HTTP_CHANNEL}</td>
 *     <td>0 = MQTT 通道，1 = HTTPS 通道，默认 MQTT。</td>
 *   </tr>
 *   <tr><td>对象存储</td>
 *     <td>{@link #STORAGE_TYPE}, {@link #STORAGE_OSS}, {@link #STORAGE_MYFTP}, {@link #STORAGE_AWS},
 *         {@link #OSS_END_POINT}, {@link #OSS_BUCKET_NAME}, {@link #OSS_ACCESS_KEY_ID}, {@link #OSS_ACCESS_KEY_SECRET},
 *         {@link #FTP_SERVER}, {@link #FTP_BUCKET_NAME}, {@link #FTP_USER_NAME}, {@link #FTP_PASSWORD},
 *         {@link #OSS_STS_AUTH_URL}, {@link #SCOPEID}, {@link #STOREID}, {@link #ZONEID}</td>
 *     <td>文件上传（日志、固件等）的云存储配置。</td>
 *   </tr>
 *   <tr><td>HTTP</td>
 *     <td>{@link #HTTP_WEB_SERVER}, {@link #HTTP_UPLOAD_SERVER}, {@link #HTTP_REQ_IP},
 *         {@link #HTTP_SESSION_TIMEOUT}, {@link #CONDIG_SERVER_URL}</td>
 *     <td>HTTPS 上传通道、配置下发、心跳等 Web 服务地址。</td>
 *   </tr>
 *   <tr><td>压缩</td>
 *     <td>{@link #CUSTMER_COMPRESS}, {@link #PRODUCT_COMPRESS}</td>
 *     <td>上行/下行 payload 是否 gzip 压缩。</td>
 *   </tr>
 *   <tr><td>功能开关</td>
 *     <td>{@link #ENABLE_HEARTBEAT}, {@link #ENABLE_RUNTIME}, {@link #ENABLE_REMOTE_CONFIG},
 *         {@link #STATUS_MANUAL_REPORT}, {@link #LOG_LEVEL}, {@link #DEVICE_TYPE}, {@link #CLIENT_ID}</td>
 *     <td>心跳开关、运行时数据采集、远程配置下发、日志级别等。</td>
 *   </tr>
 * </table>
 *
 * <h3>CRUD 行为</h3>
 * <ul>
 *   <li>{@link #update(String, String)} —— 写入 extConfig，<b>只在内存生效，不落盘</b>。适合运行时动态覆盖。</li>
 *   <li>{@link #add(CfgItem)} / {@link #add(CfgItem[])} —— 写入 configs 并立即 store() 落盘。</li>
 *   <li>{@link #update(CfgItem[])} / {@link #update(Hashtable)} —— 同 add，批量写入并落盘。</li>
 *   <li>{@link #delete(CfgItem[])} —— 从 configs 移除并 store()。</li>
 *   <li>{@link #sync(CfgItem[])} —— <b>清空 configs 后整体替换</b>（远端子配置下发用这个）。</li>
 *   <li>{@link #store()} / {@link #store(String, String)} —— 持久化到 neuconfig.properties；带 URL 的重载是下载远端配置文件并替换本地。</li>
 * </ul>
 *
 * <h3>典型用法</h3>
 * <pre>
 *   // 启动时读 MQTT 服务器地址
 *   String server = ConfigContext.getInstance().getConfig(ConfigContext.MQTT_SERVER,
 *                                                         "tcp://dev.neucore.com:1883");
 *   boolean autoReconnect = ConfigContext.getInstance().getConfig(ConfigContext.AUTO_RECONNECT, true);
 *
 *   // 运行时更新凭证（比如 MQTT clientId 刷新）
 *   ConfigContext.getInstance().update(ConfigContext.MQTT_CLIENT_ID, newClientId);
 *   ConfigContext.getInstance().update(ConfigContext.MQTT_PASSWORD, newPassword);
 *   // 注意：update(key,value) 只写内存 extConfig，下次 store() 才会落盘
 *   ConfigContext.getInstance().store();
 * </pre>
 */
public class ConfigContext implements NeulinkConst{

    private static ConfigContext configContext = new ConfigContext();

    protected IResCallback defaultResCallback = new ResCallback2Log();

    // ==================== 存储后端常量 ====================

    /** 阿里云 OSS */
    public final static String STORAGE_OSS = "OSS";
    /** @deprecated FTP 已过期，用 {@link #STORAGE_MYFTP} */
    public final static String STORAGE_FTP = "FTP";
    /** 自建 FTP */
    public final static String STORAGE_MYFTP = "MyFTP";
    /** AWS S3 */
    public final static String STORAGE_AWS = "AWS";

    // ==================== MQTT 连接参数 ====================

    /** MQTT 服务器地址，格式：tcp://host:port 或 ssl://host:port（TLS 加密） */
    public final static String MQTT_SERVER = "MQTT-Server";
    public final static String MQTT_USERNAME = "login.username";
    public final static String MQTT_PASSWORD = "login.password";
    public final static String MQTT_CLIENT_ID = "login.clientid";
    /** MQTT v5 Keep Alive（秒），默认 60 */
    public final static String KEEP_ALIVE_INTERVAL= "keepAliveInterval";
    /** MQTT v5 Connect Timeout（毫秒），默认 30000 */
    public final static String CONNECT_TIMEOUT= "connectTimeout";
    /** MQTT v5 Session Expiry Interval（秒），默认 0（立即过期） */
    public final static String SESSION_EXPIRY_INTERVAL = "sessionExpiryInterval";
    /** MQTT v5 Clean Start，默认 false（持久会话） */
    public final static String CLEAN_SESSION = "cleanSession";
    /** MQTT v5 自动重连开关，默认 true */
    public final static String AUTO_RECONNECT = "autoReconnect";
    /** MQTT v5 自动重连最大退避（毫秒） */
    public final static String MAX_RECONNECT_DELAY= "maxReconnectDelay";
    /** HTTP 连接超时（毫秒），用于 HTTP 上传通道和配置下发 */
    public final static String CONN_TIME_OUT = "connectTimeOut";
    /** HTTP 读取超时（毫秒） */
    public final static String READ_TIME_OUT = "readTimeOut";
    /** SDK 线程池等待超时（毫秒） */
    public final static String EXECUTOR_SERVICE_TIMEOUT= "executorServiceTimeout";

    // ==================== MQTT 行为 ====================

    /** MQTT 发布 QoS（0/1/2） */
    public final static String MQTT_QOS = "mqtt.qos";
    /** MQTT 发布 Retained 标志 */
    public final static String MQTT_RETAINED = "mqtt.retained";
    /** Topic 分区号（多集群路由用） */
    public final static String TOPIC_PARTITION = "Topic.Partition";
    /** Topic 模式：long / short —— 决定 topic 拼法 */
    public final static String TOPIC_MODE = "deploy.mode";
    public final static String TOPIC_LONG = "topic.long";
    public final static String TOPIC_SHORT = "topic.short";
    /** 广播开关 —— 是否订阅 bcst/# 通道 */
    public final static String BCST_ENABLE = "bcst.enable";

    // ==================== 上传通道 ====================

    /** 0 = MQTT 通道（默认），1 = HTTPS 通道 */
    public final static String  UPLOAD_CHANNEL = "upload.channel";
    public final static Integer  MQTT_CHANNEL = 0;
    public final static Integer HTTP_CHANNEL = 1;

    // ==================== 对象存储（OSS / FTP / AWS） ====================

    public final static String STORAGE_TYPE = "Storage.Type";
    public final static String OSS_END_POINT = "OSS.EndPoint";
    public final static String OSS_BUCKET_NAME = "OSS.BucketName";
    public final static String OSS_ACCESS_KEY_ID = "OSS.AccessKeyID";
    public final static String OSS_ACCESS_KEY_SECRET = "OSS.AccessKeySecret";
    public final static String FTP_SERVER = "FTP.Server";
    public final static String FTP_BUCKET_NAME = "FTP.BucketName";
    public final static String FTP_USER_NAME = "FTP.UserName";
    public final static String FTP_PASSWORD = "FTP.Password";
    public final static String OSS_STS_AUTH_URL = "oss.sts.auth.url";
    /** 阿里云 OSS 资源访问授权 ScopeId */
    public final static String SCOPEID = "ScopeId";
    /** AWS S3 Storeid / 阿里云对应 */
    public final static String STOREID = "Storeid";
    /** 区域标识，如 cn-hangzhou / us-east-1 */
    public final static String ZONEID = "Zoneid";

    // ==================== HTTP / Web ====================

    /** Web 控制台地址（心跳上报） */
    public final static String HTTP_WEB_SERVER = "http.web.server";
    /** HTTPS 上传服务器地址 */
    public final static String HTTP_UPLOAD_SERVER = "http.upload.server";
    /** HTTP 请求来源 IP（可能被 NAT 替换） */
    public final static String HTTP_REQ_IP = "http.req.ip";
    /** HTTP Session 超时（秒） */
    public final static String HTTP_SESSION_TIMEOUT = "http.session.timeout";
    /** 远程配置下发服务地址 */
    public final static String CONDIG_SERVER_URL = "config.server.url";

    // ==================== 压缩 ====================

    /** 上行（设备 → 平台）payload 是否 gzip 压缩 */
    public final static String CUSTMER_COMPRESS = "custmer.compress";
    /** 下行（平台 → 设备）payload 是否 gzip 压缩 */
    public final static String PRODUCT_COMPRESS = "producter.compress";

    // ==================== 功能开关 ====================

    /** 心跳开关 —— false 时 SDK 不发心跳 */
    public final static String ENABLE_HEARTBEAT = "enable.heartbeat";
    /** 运行时数据上报开关（CPU/内存/磁盘等） */
    public final static String ENABLE_RUNTIME = "enable.runtime";
    /** 远程配置下发开关 */
    public final static String ENABLE_REMOTE_CONFIG = "enable.remote.config";
    /** 手动模式状态上报 —— 非周期性，事件驱动 */
    public final static String STATUS_MANUAL_REPORT = "status.manual.report";
    /** 日志级别（debug/info/warn/error） */
    public final static String LOG_LEVEL = "NeuLogUtils.Level";
    /** 设备类型标识（由产品定义） */
    public final static String DEVICE_TYPE = "device.type";
    /** 业务层 clientId（和 MQTT_CLIENT_ID 区别：这个是平台侧业务 ID） */
    public final static String CLIENT_ID = "ClientId";

    private String TAG = TAG_PREFIX+"ConfigContext";

    // ==================== 内部存储 ====================

    /** 默认值表 —— {@link #loadDefault()} 加载，当前空实现 */
    private Properties defaultConfig = new Properties();
    /**
     * 加载默认值 —— 当前空实现。
     * <p>
     * 子类或未来可以 override 它往 defaultConfig 里塞默认值，
     * 这样 getConfig(key, defaultValue) 不传 defaultValue 时也有兜底。
     */
    void loadDefault() {
    }
    /**
     * 运行时扩展配置（内存）。
     * <p>
     * 通过 {@link #update(String, String)} 或 {@link #setExtConfig(Properties)} 注入，
     * 优先级高于磁盘 configs，<b>不随 store() 落盘</b>。
     */
    private Properties extConfig = new Properties();
    /**
     * 持久化配置 —— 直接对 neuconfig.properties 读写。
     * 构造时 {@link #load()} 从文件加载，CRUD 方法操作的就是这个对象。
     */
    private Properties configs = new Properties();
    private Context context = null;

    /** 最终配置文件完整路径：{root}/neucore/config/neuconfig.properties */
    private String configFile = null;
    /**
     * 私有构造 —— 单例，由 {@link #getInstance()} 统一入口。
     * <p>
     * 动作：
     * <ol>
     *   <li>用 {@link DeviceUtils#getConfigPath(Context)} 算出 {root}/neucore/config</li>
     *   <li>目录不存在就 mkdirs()</li>
     *   <li>{@code neuconfig.properties} 不存在就 createNewFile()</li>
     *   <li>调 {@link #load()} 从文件加载到内存 configs</li>
     * </ol>
     */
    private ConfigContext(){
        configFile = DeviceUtils.getConfigPath(ContextHolder.getInstance().getContext());
        File tmp = new File(configFile);
        tmp.mkdirs();
        configFile = configFile+"/neuconfig.properties";
        tmp = new File(configFile);
        if(!tmp.exists()){
            try {
                tmp.createNewFile();
            }catch(Exception ex){
                NeuLogUtils.eTag(TAG,"init ConfigContext",ex);
            }
        }
        load();
    }

    /** 配置文件完整路径（调试用）。 */
    public String getConfigFile(){
        return configFile;
    }

    /** 获取单例实例（唯一公开入口）。 */
    public static ConfigContext getInstance(){
        return configContext;
    }

    /**
     * 从 neuconfig.properties 加载到 {@link #configs}。
     * <p>
     * 合并逻辑：defaultConfig 里有但 properties 里没有的 key，
     * 用 {@link #getConfigValue} 取默认值补进去。
     */
    private void load(){

        FileReader reader = null;
        try {
            loadDefault();
            Properties properties = new Properties();
            reader = new FileReader(configFile);
            properties.load(reader);
            Iterator<String> keys = defaultConfig.stringPropertyNames().iterator();
            while (keys.hasNext()){
                String key = keys.next();
                if(!properties.containsKey(key)){
                    properties.setProperty(key,getConfig(key));
                }
            }
            configs = properties;
        } catch (IOException e) {
            NeuLogUtils.eTag(TAG,"load",e);
        }
        finally {
            if(reader!=null){
                try {
                    reader.close();
                } catch (IOException e) {
                }
            }
        }

    }

    /**
     * 从远端下载配置文件并整体替换本地 neuconfig.properties。
     * <p>
     * 下载完成后临时文件 move 覆盖 configFile，原文件没有保留（相当于 sync 语义）。
     *
     * @param request_id HTTP 请求 ID（NeuHttpHelper 用）
     * @param url 配置文件下载地址
     */
    public void store(String request_id, String url){
        try {
            File tmpFile = NeuHttpHelper.dld2File(context,request_id,url);
            FileUtils.move(tmpFile,new File(configFile));
            tmpFile.delete();
        } catch (IOException e) {
            throw new NeulinkException(STATUS_500,e.getMessage());
        }
    }

    /**
     * 把当前 configs 落盘到 neuconfig.properties。
     * <p>
     * <b>只写 configs，不写 extConfig</b>。extConfig 是运行时覆盖，永远不落盘。
     * 文件格式是标准 Java Properties（ISO-8859-1，Unicode 转义）。
     */
    public void store(){
        FileWriter writer = null;
        try {
            writer = new FileWriter(configFile);
            configs.store(writer,"change by system");
        }
        catch (Exception e){}
        finally {
            if(writer!=null){
                try {
                    writer.close();
                } catch (IOException e) {
                }
            }
        }
    }

    /**
     * 运行时覆盖某个配置 key —— <b>只写内存 extConfig，不落盘</b>。
     * <p>
     * 优先级高于磁盘 configs，但低于环境变量。
     * 典型用途：MQTT clientId 到期刷新，运行时调这个换一套凭证，当前进程立即生效，
     * 下次 SDK 重启后回到磁盘值（除非同时调了 store()）。
     */
    public void update(String key,String value){
        if(extConfig==null){
            extConfig = new Properties();
        }
        if(ObjectUtil.isNotEmpty(key) && ObjectUtil.isNotEmpty(value)){
            extConfig.setProperty(key,value);
        }
    }

    /**
     * 整体替换 extConfig（运行时覆盖表）。
     * <p>
     * 传 null 不生效（有 null guard）。替换后原来的 extConfig 被丢弃。
     */
    public void setExtConfig(Properties extConfig){
        if(extConfig!=null){
            this.extConfig = extConfig;
        }
    }

    /**
     * 新增单条配置（写入 configs 并立即 store() 落盘）。
     * <p>
     * 与 {@link #update(String, String)} 不同：add 会立即持久化。
     */
    public synchronized void add(CfgItem items){
        configs.setProperty(items.getKeyName(),items.getValue());
        store();
    }

    /** 批量新增 —— 全部写 configs 后统一 store()。 */
    public synchronized void add(CfgItem[] items){
        int len=items==null?0:items.length;
        for(int i=0;i<len;i++){
            configs.setProperty(items[i].getKeyName(),items[i].getValue());
        }
        if(len>0){
            store();
        }
    }

    /** 批量更新 —— 等价于批量 add（configs.setProperty 本身就是覆盖）。 */
    public synchronized void update(CfgItem[] items){
        int len=items==null?0:items.length;
        for(int i=0;i<len;i++){
            configs.setProperty(items[i].getKeyName(),items[i].getValue());
        }
        if(len>0){
            store();
        }
    }

    /** 从 Hashtable 批量更新 configs（同步锁），全部写完后 store() 落盘。 */
    public synchronized void update(Hashtable<String,String> items){
        if(ObjectUtil.isNotEmpty(items)){
            int size = items.size();
            String[] keys = new String[size];
            items.keySet().toArray(keys);
            for (String key:keys){
                configs.setProperty(key,items.get(key));
            }
            store();
        }
    }

    /**
     * 批量删除 —— 从 configs 移除指定 key 并 store()。
     * <p>
     * 注意：只改 configs（磁盘层），不动 extConfig（运行时覆盖层）。
     * 如果 extConfig 里有同名 key，getConfig 仍会返回那个值。
     */
    public synchronized void delete(CfgItem[] items){
        int len=items==null?0:items.length;
        for(int i=0;i<len;i++){
            configs.remove(items[i].getKeyName());
        }
        if(len>0){
            store();
        }
    }

    /**
     * <b>整体替换</b> configs —— 先 new Properties() 重建一个，再 store() 覆盖原文件。
     * <p>
     * 用于远端配置下发场景：平台推送一整套配置过来，设备端直接替换本地。
     * 被替换前的 configs 不会 merge，原来有但 items 里没有的 key 全部丢失。
     */
    public synchronized void sync(CfgItem[] items){
        int len=items==null?0:items.length;
        Properties properties = new Properties();
        for(int i=0;i<len;i++){
            properties.setProperty(items[i].getKeyName(),items[i].getValue());
        }
        configs = properties;
        store();
    }

    /** 返回当前磁盘层 configs 对象（直接引用，修改会影响后续 getConfig）。 */
    public Properties getConfigs(){
        return configs;
    }

    /** 读取配置（无默认值）。找不到时返回 null。 */
    public String getConfig(String key){
        return getConfig(key,null);
    }

    /** 读取字符串配置，带默认值。 */
    public String getConfig(String key, String defaultValue){
        return getConfigValue(key,defaultValue);
    }

    /** 读取 int 配置，带默认值。内部用 {@link Integer#valueOf(String)}，格式非法会抛 NumberFormatException。 */
    public int getConfig(String key, int defaultValue){
        return Integer.valueOf(getConfigValue(key,defaultValue));

    }

    /** 读取 long 配置，带默认值。 */
    public long getConfig(String key, long defaultValue){
        return Long.valueOf(getConfigValue(key,defaultValue));
    }

    /** 读取 double 配置，带默认值。 */
    public double getConfig(String key, double defaultValue){
        return Double.valueOf(getConfigValue(key,defaultValue));
    }

    /** 读取 boolean 配置，带默认值。只认 "true"/"false"（case-insensitive）。 */
    public Boolean getConfig(String key, boolean defaultValue){
        return Boolean.valueOf(getConfigValue(key,defaultValue));
    }

    /**
     * 真正的读取逻辑 —— 按优先级从高到低依次尝试：
     * <ol>
     *   <li>{@link System#getenv()} 系统环境变量</li>
     *   <li>{@link #extConfig} 运行时覆盖层</li>
     *   <li>{@link #configs} 磁盘层（neuconfig.properties）</li>
     *   <li>{@link #defaultConfig} 默认值表</li>
     *   <li>getConfig(key, defaultValue) 调用者传入的 defaultValue</li>
     * </ol>
     */
    private String getConfigValue(String key, Object defaultValue){
        String value = System.getenv().get(key);
        if(ObjectUtil.isNotEmpty(value)){
            return value;
        }
        return extConfig.getProperty(key,configs.getProperty(key,getDefaultValue(key,String.valueOf(defaultValue))));
    }

    /** defaultValue 非 null 直接返回，否则回退 defaultConfig 里查。 */
    private String getDefaultValue(String key,String defaultValue){
        if(defaultValue!=null){
            return defaultValue;
        }
        String setting = defaultConfig.getProperty(key);

        return setting;
    }

    public IResCallback getDefaultResCallback() {
        return defaultResCallback;
    }
}
