# 定位 P95 和极端帧

只读已有记录，JDK 25 即可。每次用新目录；第三个参数可省略，省略时没有 D3D12 耗时。

```text
java tools/StageTails.java capture.jfr report native.csv
```

1. 看 `summary.txt`。每个测试窗口独立排名，P95 和 P99 用 `ceil(n*p)-1` 的零基下标。先看 P93–P97 里反复出现的增量，再看 P95 相邻两帧、P99、最差五帧。基准值取同窗口 P25–P75 帧内该段实际观测值的中位数。没有基准的分支只列原值，不把缺测当成 0。小窗口只能说明这些实际帧。
2. 在 `frames.csv` 按 `group,index` 找前后帧（文件按慢到快排列），核对 `frame,camera,sequence`、视角和 `missing`。`tail-stages.csv` 列尾帧各段耗时、基准、差值、基准覆盖数。`timeline.csv` 按主机开始时间排序，留有原始时间、工作量、分支、上传代次和 GL 时间戳。`units=-1` 表示未提供，含义随阶段而定，如复制像素、源数量、轮询次数或程序缓存命中。
3. CPU 为主线程墙钟，按实际帧边界裁剪，重叠处只算最内层；`mc.*` 包含相邻边界间的杂项，`uncovered` 是未覆盖空档。Worker 按相机和请求序号关联，`Overlap` 是工作阶段与主线程等待的交集，只能提示可能的阻塞点。GC 重叠为 JFR 时钟近似对齐。GL 为同一上下文的时间戳间隔，可包含队列依赖和饥饿；D3D12 为同一命令列表上的计时，DXGI 为交付调用分段。**不要跨通道相加，也不要把 GPU 父段和子段相加。** 对照前帧 GPU、同序号提交和等待再判断因果。
4. 先核对窗口帧数、序号断点、JFR 丢失和原生 CSV 末尾的 dropped / incomplete。重复原生序号无法消歧时跳过；GL 事件用 id 配对，未完成、池满、丢失或错配均不填耗时。记录末端可能来不及收到异步结果。没有基准窗口时仅按连续 runTick 返回间隔列出，可能含菜单、加载，不能替代正式基准。

## 诊断开关（均不自行启动录制）

- `-Dluminaengine.stageTiming=true`：现有 JFR 录制中启用 `luminaengine.Stage`、`luminaengine.StageInterval`、`luminaengine.FrameDeliveryTiming`，保留零阈值。使用原有 benchmark 窗口名时同时启用 `-Dluminaengine.componentTiming=true`。不依赖旧的长帧过滤。
- 另加 `-Dluminaengine.stageGlTiming=true`：启用 `luminaengine.GlStage`，查询池上限 256 对，结果可用后才读，不追加等待或 flush。只开 CPU 时不插 GL 时间戳。
- 原生适配层另需 `-Dluminaengine.nativeGpuTiming=true`，环境变量 `RTR_RTXPT_GPU_PROFILE` 指向本次独立 CSV，`RTR_RTXPT_GPU_TIMING=1`、`RTR_RTXPT_GPU_STAGE_TIMING=1`、`RTR_RTXPT_GPU_PROFILE_STRIDE=1`。保留原有有界异步导出，不扩大查询池。只用同一次运行的文件，避免把不同会话重复序号拼在一起。
- 详细计时本身有成本；用于定位，关闭后再比较正式帧时间。
