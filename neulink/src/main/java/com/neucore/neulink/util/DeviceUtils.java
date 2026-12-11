
package com.neucore.neulink.util;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Build;
import android.os.CpuUsageInfo;
import android.os.Environment;
import android.os.Parcel;
import android.os.StatFs;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.annotation.RequiresApi;

import com.neucore.neulink.log.NeuLogUtils;
import com.neucore.neulink.NeulinkConst;
import com.neucore.neulink.impl.cmd.msg.DiskInfo;
import com.neucore.neulink.impl.cmd.msg.SDInfo;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.LineNumberReader;
import java.lang.reflect.Method;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Map;
import java.util.UUID;

import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.StrUtil;

/**
 * 设备工具类 —— 路径 / 硬件信息 / 网络信息。
 *
 * <h3>路径体系</h3>
 * 所有路径都从一个"根"开始，根的选择逻辑：
 * <ol>
 *   <li>先检查 SD 卡是否挂载（{@link Environment#getExternalStorageState()}）。
 *   <li>SD 卡挂载 → 根 = {@link Environment#getExternalStorageDirectory()}
 *       （Android 4.0+ 返回 {@code /storage/emulated/0}，旧系统别名 {@code /storage/sdcard0}）。
 *   <li>SD 卡未挂载 / 无 SD 卡 → 根 = {@link Context#getCacheDir()}
 *       即 {@code /data/data/<package>/cache}。
 *   <li>Android 10+ Scoped Storage 下根目录探测不可写时，自动回退到 {@code context.getCacheDir()}。
 * </ol>
 *
 * 根目录确定后，再拼一个固定子目录 {@code neucore}，最后由各路径方法再拼一层：
 *
 * <pre>
 *   getNeucore / getFilesDir / getExternalFilesDir / getCacheDir / getExternalCacheDir
 *       → {root}/neucore/
 *   getConfigPath   → {root}/neucore/config/
 *   getDBPath       → {root}/neucore/databases/
 *   getLogPath      → {root}/neucore/logs/
 *   getTmpPath      → {root}/neucore/temp/
 * </pre>
 *
 * 其中 {@code getFilesPath} 走 DISK_TYPE 时返回 {root}/neucore/（files 存储），
 * 走 SDCARD_TYPE 时返回 {root}/neucore/（外部存储）。
 *
 * <h3>存储类型</h3>
 * 由 {@link #getStoreType()} 决定，只看 SD 卡是否挂载：
 * <ul>
 *   <li>{@link #SDCARD_TYPE} = 0 — SD 卡已挂载，路径走 {@code /storage/.../neucore}
 *   <li>{@link #DISK_TYPE}   = 1 — SD 卡未挂载，路径走 {@code /data/data/<pkg>/cache}
 * </ul>
 *
 * <h3>设备 ID 生成优先级</h3>
 * {@link #getDeviceId(Context)}：
 * <ol>
 *   <li>CPU Serial（{@code cat /proc/cpuinfo} 里的 Serial 字段）
 *   <li>有线网卡 MAC（{@link #getMacAddress()}）
 *   <li>Wi-Fi 网卡 MAC（同上）
 *   <li>{@link Settings.Secure#ANDROID_ID}
 * </ol>
 *
 * @author Jeff 2013-11-23
 */
public class DeviceUtils implements NeulinkConst{

	private static String TAG = TAG_PREFIX+"DeviceUtils";

	/** SD 卡已挂载，路径走 {@code Environment.getExternalStorageDirectory()/neucore} */
	public static final int SDCARD_TYPE = 0;
	/** SD 卡未挂载，路径走 {@code context.getCacheDir()/neucore} */
	public static final int DISK_TYPE = 1;

	/**
	 * 路径根 —— 选择 SD 卡外部存储 或 应用私有缓存。
	 * <p>
	 * Android 4.0+：SD 卡挂载时 = {@code /storage/emulated/0}（旧系统别名 {@code /storage/sdcard0}）；
	 * 未挂载时 = {@code /data/data/<package>/cache}。
	 * <p>
	 * Android 10+ Scoped Storage：顶层目录不可创建时自动回退到 {@code context.getCacheDir()}。
	 */
	private static String getFileRoot(Context context) {
		File root = null;
		String path = null;
		boolean sdCardExist = true;
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
			sdCardExist = Environment.getExternalStorageState()
					.equals(Environment.MEDIA_MOUNTED);
		}
		int type = getStoreType();
		NeuLogUtils.iTag(TAG, "getFileRoot: storeType=" + (type == SDCARD_TYPE ? "SDCARD_TYPE" : "DISK_TYPE")
				+ ", sdCardExist=" + sdCardExist);
		if (type == SDCARD_TYPE|| sdCardExist) {
			root = Environment.getExternalStorageDirectory();
			path = root.toString();
			if (Build.VERSION.SDK_INT < 23) {
				if (path.equals("/storage/emulated/0")) {
					path = "/storage/sdcard0";
				}
			}
			//Scoped Storage(Android 10+)等虚拟/受限环境下外部存储顶层目录不可创建，
			//探测不可写时回退应用私有缓存目录，保证config/logs/db/crash均可写
			File probe = new File(path, "neucore");
			if (!probe.exists() && !probe.mkdirs()) {
				NeuLogUtils.wTag(TAG, "getFileRoot: SD 卡不可写, 回退到 context.getCacheDir()");
				root = context.getCacheDir();
				path = root.toString();
			}
		}
		else{
			root = context.getCacheDir();
			path = root.toString();
		}
		NeuLogUtils.iTag(TAG, "getFileRoot: " + path);
		return path;
	}

	/**
	 * 项目统一根目录 —— {root}/neucore/
	 * <p>
	 * 内部方法，其他公开路径方法最终都落到这里再拼子目录。
	 */
	public static String getNeucore(Context context){
		String rootPath = getFileRoot(context);

		if(rootPath.endsWith("/")){
			rootPath = rootPath.substring(0,rootPath.length()-1);
		}
		String sub = "neucore";
		mkidrs(rootPath,sub);
		String path = rootPath+File.separator+sub;
		return path;
	}

	/** 创建子目录并返回绝对路径，已存在则直接返回。 */
	private static String mkidrs(String path,String sub){
		File file = new File(path, sub);
		file.mkdirs();
		return file.getAbsolutePath();
	}

	/**
	 * 外部存储根目录（{root}/neucore/）。
	 * <p>
	 * 同名覆盖 {@link Context#getExternalFilesDirs}，
	 * 实际返回的是 {root}/neucore，其中 root 根据 SD 卡挂载状态决定。
	 */
	public static String getExternalFilesDir(Context context){
		return getNeucore(context);
	}

	/**
	 * 应用私有 files 根目录（{root}/neucore/）。
	 * <p>
	 * 同名覆盖 {@link Context#getFilesDir}，
	 * 实际返回的是 {root}/neucore，不区分 files / external。
	 */
	public static String getFilesDir(Context context){
		return getNeucore(context);
	}

	/**
	 * 外部缓存根目录（{root}/neucore/）。
	 * <p>
	 * 同名覆盖 {@link Context#getExternalCacheDir}，
	 * 实际返回 {root}/neucore。
	 */
	public static String getExternalCacheDir(Context context){
		return getNeucore(context);
	}

	/**
	 * 应用私有 cache 根目录（{root}/neucore/）。
	 * <p>
	 * 同名覆盖 {@link Context#getCacheDir}，
	 * 实际返回 {root}/neucore。
	 */
	public static String getCacheDir(Context context){
		return getNeucore(context);
	}

	/**
	 * files 存储根 —— 非 SD 卡走 files，SD 卡走 external。
	 * <p>
	 * 两种分支最终路径一致（都是 {root}/neucore/），
	 * 但调用者表达上区分了"files 语义"和"external 语义"。
	 */
	private static String getFilesPath(Context context){
		int type = getStoreType();
		if(type== DISK_TYPE){
			// /data/data/<pkg>/files 下 neucore 目录
			return getFilesDir(context);
		}
		// /storage/sdcard0 下 neucore 目录
		return getExternalFilesDir(context);
	}

	/**
	 * cache 存储根 —— 非 SD 卡走 cache，SD 卡走 externalCache。
	 * <p>
	 * 用于临时文件、日志等可丢弃数据。
	 */
	private static String getCachePath(Context context){
		int type = getStoreType();
		String path;
		if(type== DISK_TYPE){
			path = getCacheDir(context);
		}
		else{
			path = getExternalCacheDir(context);
		}
		new File(path).mkdirs();
		return path;
	}

	/** 临时目录 —— {root}/neucore/temp/，可被清理。 */
	public static String getTmpPath(Context context){
		String path = getCachePath(context);
		return mkidrs(path,"temp");
	}

	/** 日志目录 —— {root}/neucore/logs/。 */
	public static String getLogPath(Context context){
		String path = getCachePath(context);
		return mkidrs(path,"logs");
	}

	/** SQLite 数据库目录 —— {root}/neucore/databases/。 */
	public static String getDBPath(Context context){
		String path = getFilesPath(context);
		return mkidrs(path,"databases");
	}

	/**
	 * 配置文件目录 —— {root}/neucore/config/。
	 * <p>
	 * 使用示例：读 TLS CA 证书
	 * <pre>
	 *   File caFile = new File(DeviceUtils.getConfigPath(ctx), "ca.pem");
	 * </pre>
	 */
	public static String getConfigPath(Context context){
		String path = getFilesPath(context);
		return mkidrs(path,"config");
	}

	/**
	 * 获取当前应存储在内存中还是存储在SDCard中
	 * @return
	 */
	public static int getStoreType(){
		if (!Environment.getExternalStorageState().equals(
				Environment.MEDIA_MOUNTED)) {
			return DISK_TYPE;
		}else{
			return SDCARD_TYPE;
		}
	}
    /**
     *
     * @return
     */
    public static String getBrand() {
        return android.os.Build.BRAND;
    }

    /**
     *
     * @return
     */
    public static String getModel() {
        return android.os.Build.MODEL;
    }

    /**
     * IMEI
     *
     * @param context
     * @return
     */
    @SuppressLint("MissingPermission")
	public static String getImei(Context context) {
        TelephonyManager tm = (TelephonyManager) context
                .getSystemService(Context.TELEPHONY_SERVICE);
        return tm.getDeviceId();
    }
    /**
     * @return
     */
    public static String getOsVersion() {
        return "android" + android.os.Build.VERSION.SDK_INT;
    }

	protected static volatile UUID uuid;

	/**
	 * 默认设备Id的获取规则<br/>
	 * 先读取cpu-sn；如果有则返回；<br/>
	 * 如果为空，则读取有线网络的mac地址，不为空直接返回；<br/>
	 * 如果为空，则读取Wi-Fi的mac地址，不为空直接返回；<br/>
	 * 如果mac地址为空，则读取ANDROID_ID返回；<br/>
	 * @param context
	 * @return
	 */
	public static String getDeviceId(Context context){
		String deviceId = getCPUSN(context);
		if("0000000000000000".equalsIgnoreCase(deviceId)){
			deviceId = getMacAddress();
			if(ObjectUtil.isNotEmpty(deviceId)){
				deviceId = deviceId.replace(":","");
			}
			if(ObjectUtil.isEmpty(deviceId)){
				deviceId = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
			}
		}
		return deviceId;
	}

	private static String getCPUSN(Context context){

		String str = "", strCPU = "", cpuAddress = "0000000000000000";
		try {
			Map<String,String> result = ShellExecutor.execute(context,"cat /proc/cpuinfo");
			String success = result.get("success");
			if("1".equals(success)){
				//读取CPU信息
				String stdout = result.get("stdout");
				InputStreamReader ir = new InputStreamReader(new BufferedInputStream(new ByteArrayInputStream(stdout.getBytes(StandardCharsets.UTF_8))));
				LineNumberReader input = new LineNumberReader(ir);
				//查找CPU序列号
				for (int i = 1; i < 100; i++) {
					str = input.readLine();
					if (str != null) {
						//查找到序列号所在行
						if (str.indexOf("Serial") > -1) {
							//提取序列号
							strCPU = str.substring(str.indexOf(":") + 1,
									str.length());
							//去空格
							cpuAddress = strCPU.trim();
							break;
						}
					} else {
						//文件结尾
						break;
					}
				}
				input.close();
			}
		} catch (Exception e) {
			//赋予默认值
			NeuLogUtils.eTag(TAG, e.getMessage(), e);
		}
		return cpuAddress;
	}

	public static String getNpuMode(Context context){
		String str = "", strNPU = "", npuVersion = "0000000000000000";
		try{
			String dir = getCacheDir(context);
			File file = new File(dir+File.separator+"npu");
			if(file.exists()){
				BufferedReader bufferedReader = new BufferedReader(new FileReader(file));
				npuVersion = bufferedReader.readLine();
				bufferedReader.close();
			}
			else{
				Map<String,String> result = ShellExecutor.execute(context,"dmesg | grep -i 'Galcore version'");
				String success = result.get("success");
				if("1".equals(success)){
					//读取CPU信息
					String stdout = result.get("stdout");
					InputStreamReader ir = new InputStreamReader(new BufferedInputStream(new ByteArrayInputStream(stdout.getBytes(StandardCharsets.UTF_8))));
					LineNumberReader input = new LineNumberReader(ir);
					//查找CPU序列号
					for (int i = 1; i < 100; i++) {
						str = input.readLine();
						if (str != null) {
							//查找到序列号所在行
							if (str.indexOf(" version ") > -1) {
								//提取序列号
								strNPU = str.substring(str.indexOf(":") + 9,
										str.length());
								//去空格
								npuVersion = strNPU.trim();
								break;
							}
						} else {
							//文件结尾
							break;
						}
					}
					input.close();
				}

				if(!"0000000000000000".equals(npuVersion)){
					BufferedWriter bufferedWriter = new BufferedWriter(new FileWriter(file));
					bufferedWriter.write(npuVersion);
					bufferedWriter.flush();
					bufferedWriter.close();
				}
			}

		}
		catch (Exception ex){
			ex.printStackTrace();
		}
		return npuVersion;
	}

	public static String getMacAddress() {
		return MacHelper.getMacAddress(ContextHolder.getInstance().getContext());
	}

	public static String getIpAddress(Context context){
		String hostIp = null;
		try {
			Enumeration nis = NetworkInterface.getNetworkInterfaces();
			InetAddress ia = null;
			while (nis.hasMoreElements()) {
				NetworkInterface ni = (NetworkInterface) nis.nextElement();
				Enumeration<InetAddress> ias = ni.getInetAddresses();
				while (ias.hasMoreElements()) {
					ia = ias.nextElement();
					if (ia instanceof Inet6Address) {
						continue;// skip ipv6
					}
					String ip = ia.getHostAddress();
					if (!"127.0.0.1".equals(ip)) {
						hostIp = ia.getHostAddress();
						break;
					}
				}
			}
		} catch (SocketException e) {
			NeuLogUtils.eTag(TAG,e.getMessage(),e);
		}
		return hostIp;
	}

	private static String intToIp(int i)  {
		return (i & 0xFF)+ "." + ((i >> 8 ) & 0xFF) + "." + ((i >> 16 ) & 0xFF) +"."+((i >> 24 ) & 0xFF );
	}

	@RequiresApi(api = Build.VERSION_CODES.N)
	public static CpuUsageInfo getCpuRate(){
		return android.os.CpuUsageInfo.CREATOR.createFromParcel(Parcel.obtain());
	}

	public static DiskInfo readSystem() {
		File root = Environment.getRootDirectory();
		StatFs sf = new StatFs(root.getPath());
		long blockSize = sf.getBlockSizeLong();
		long blockCount = sf.getBlockCountLong();
		long availCount = sf.getAvailableBlocksLong();
		DiskInfo diskInfo = new DiskInfo();
		diskInfo.setTotal(blockSize*blockCount/1024/1024);
		diskInfo.setUsed(blockSize*blockCount/1024/1024-availCount*blockSize/1024/1024);

		return diskInfo;
	}
	public static SDInfo readSD() {
		int type = getStoreType();
		if(SDCARD_TYPE!=type){
			return null;
		}
		File root = Environment.getExternalStorageDirectory();
		StatFs sf = new StatFs(root.getPath());
		long blockSize = sf.getBlockSizeLong();
		long blockCount = sf.getBlockCountLong();
		long availCount = sf.getAvailableBlocksLong();
		SDInfo sdInfo = new SDInfo();
		sdInfo.setTotal(blockSize*blockCount/1024/1024);
		sdInfo.setUsed(blockSize*blockCount/1024/1024-availCount*blockSize/1024/1024);

		return sdInfo;
	}

	public static boolean isSDCardExit(){
		return Environment.getExternalStorageState().equals(android.os.Environment.MEDIA_MOUNTED);
	}

	public static String getSystemProperties(String key, String def) {
		try {
			Method systemProperties_get = Class.forName("android.os.SystemProperties").getMethod("get", String.class);
			String ret = (String) systemProperties_get.invoke(null, key);
			NeuLogUtils.dTag(TAG, key + "= " + ret);
			if (ret != null && !StrUtil.isEmpty(ret)){
				return ret;
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		return def;
	}

	public static String getSystemPropertiesCrop(String key, String def) {
		try {
			Method systemProperties_get = Class.forName("android.os.SystemProperties").getMethod("get", String.class);
			String ret = (String) systemProperties_get.invoke(null, key);
			NeuLogUtils.dTag(TAG, key + "= " + ret);
			if (ret != null && !StrUtil.isEmpty(ret)){
				Log.e(TAG, "---------->>>>>>>> 当前系统是最新版本：getprop ro.product.build.dim  未裁剪过 原始的  =  " + ret);

				String value = null;
				String strVer = ret;
				int end = strVer.length();
				if (strVer.contains("V")) {
					int index = strVer.lastIndexOf("V");
					value = strVer.substring(index, end);
				} else if (strVer.contains("v")) {
					int index = strVer.lastIndexOf("v");
					value = strVer.substring(index, end);
				}
				Log.e(TAG, "---------->>>>>>>> 当前系统是最新版本：getprop ro.product.build.dim  裁剪过的  =  " + value);

				return value;
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		return def;
	}

	public static String getSkuToken(){
		String line = null;
		File config = new File(getNeucore(ContextHolder.getInstance().getContext())+File.separator+"license.conf");
		if(config.exists()){
			BufferedReader bufferedReader = null;
			try {
				int index = 0;
				bufferedReader = new BufferedReader(new FileReader(config));
				while (index < 2) {
					index++;
					line = bufferedReader.readLine();
					if(index==2){
						int idx = -1;
						if((idx=line.indexOf("="))!=-1){
							line = line.substring(idx+1);
						}
						break;
					}
				}
			}
			catch (Exception ex){
				ex.printStackTrace();
			}
			finally {
				if(bufferedReader!=null){
					try {
						bufferedReader.close();
					} catch (IOException e) {
					}
				}
			}
		}
		NeuLogUtils.dTag(TAG, "SkuToken="+line);
		return line;
	}
}
