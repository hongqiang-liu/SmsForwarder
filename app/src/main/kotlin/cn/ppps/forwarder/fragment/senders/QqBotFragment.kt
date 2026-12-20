package cn.ppps.forwarder.fragment.senders

import android.content.ClipboardManager
import android.content.Context
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.viewModels
import cn.ppps.forwarder.R
import cn.ppps.forwarder.core.BaseFragment
import cn.ppps.forwarder.core.Core
import cn.ppps.forwarder.database.entity.Sender
import cn.ppps.forwarder.database.viewmodel.BaseViewModelFactory
import cn.ppps.forwarder.database.viewmodel.SenderViewModel
import cn.ppps.forwarder.databinding.FragmentSendersQqBotBinding
import cn.ppps.forwarder.entity.MsgInfo
import cn.ppps.forwarder.entity.setting.QqBotSetting
import cn.ppps.forwarder.utils.CommonUtils
import cn.ppps.forwarder.utils.KEY_SENDER_CLONE
import cn.ppps.forwarder.utils.KEY_SENDER_ID
import cn.ppps.forwarder.utils.KEY_SENDER_TEST
import cn.ppps.forwarder.utils.KEY_SENDER_TYPE
import cn.ppps.forwarder.utils.Log
import cn.ppps.forwarder.utils.SettingUtils
import cn.ppps.forwarder.utils.XToastUtils
import cn.ppps.forwarder.utils.sender.QqBotUtils
import com.google.gson.Gson
import com.jeremyliao.liveeventbus.LiveEventBus
import com.xuexiang.xaop.annotation.SingleClick
import com.xuexiang.xpage.annotation.Page
import com.xuexiang.xrouter.annotation.AutoWired
import com.xuexiang.xrouter.launcher.XRouter
import com.xuexiang.xui.utils.CountDownButtonHelper
import com.xuexiang.xui.widget.actionbar.TitleBar
import com.xuexiang.xui.widget.dialog.materialdialog.DialogAction
import com.xuexiang.xui.widget.dialog.materialdialog.MaterialDialog
import io.reactivex.SingleObserver
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.disposables.Disposable
import io.reactivex.schedulers.Schedulers
import java.util.Date

@Page(name = "QQ机器人")
@Suppress("PrivatePropertyName")
class QqBotFragment : BaseFragment<FragmentSendersQqBotBinding?>(), View.OnClickListener {

    private val TAG: String = QqBotFragment::class.java.simpleName
    private var titleBar: TitleBar? = null
    private val viewModel by viewModels<SenderViewModel> { BaseViewModelFactory(context) }
    private var mCountDownHelper: CountDownButtonHelper? = null

    @JvmField
    @AutoWired(name = KEY_SENDER_ID)
    var senderId: Long = 0

    @JvmField
    @AutoWired(name = KEY_SENDER_TYPE)
    var senderType: Int = 0

    @JvmField
    @AutoWired(name = KEY_SENDER_CLONE)
    var isClone: Boolean = false

    override fun initArgs() {
        XRouter.getInstance().inject(this)
    }

    override fun viewBindingInflate(
        inflater: LayoutInflater,
        container: ViewGroup,
    ): FragmentSendersQqBotBinding {
        return FragmentSendersQqBotBinding.inflate(inflater, container, false)
    }

    override fun initTitle(): TitleBar? {
        titleBar = super.initTitle()!!.setImmersive(false).setTitle(R.string.qq_bot)
        return titleBar
    }

    /**
     * 初始化控件
     */
    override fun initViews() {
        //测试按钮增加倒计时，避免重复点击
        mCountDownHelper = CountDownButtonHelper(binding!!.btnTest, SettingUtils.requestTimeout)
        mCountDownHelper!!.setOnCountDownListener(object : CountDownButtonHelper.OnCountDownListener {
            override fun onCountDown(time: Int) {
                binding!!.btnTest.text = String.format(getString(R.string.seconds_n), time)
            }

            override fun onFinished() {
                binding!!.btnTest.text = getString(R.string.test)
            }
        })

        //创建标签按钮
        CommonUtils.createTagButtons(requireContext(), binding!!.glTitleTemplate, binding!!.etTitleTemplate)

        //新增
        if (senderId <= 0) {
            titleBar?.setSubTitle(getString(R.string.add_sender))
            binding!!.btnDel.setText(R.string.discard)
            return
        }

        //编辑
        binding!!.btnDel.setText(R.string.del)
        Core.sender.get(senderId)
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe(object : SingleObserver<Sender> {
                override fun onSubscribe(d: Disposable) {}

                override fun onError(e: Throwable) {
                    e.printStackTrace()
                    Log.e(TAG, "onError:$e")
                }

                override fun onSuccess(sender: Sender) {
                    if (isClone) {
                        titleBar?.setSubTitle(getString(R.string.clone_sender) + ": " + sender.name)
                        binding!!.btnDel.setText(R.string.discard)
                    } else {
                        titleBar?.setSubTitle(getString(R.string.edit_sender) + ": " + sender.name)
                    }
                    binding!!.etName.setText(sender.name)
                    binding!!.sbEnable.isChecked = sender.status == 1
                    val settingVo = Gson().fromJson(sender.jsonSetting, QqBotSetting::class.java)
                    Log.d(TAG, "load setting: appId=${settingVo?.appId}, targetType=${settingVo?.targetType}")
                    if (settingVo != null) {
                        binding!!.etAppId.setText(settingVo.appId)
                        binding!!.etAppSecret.setText(settingVo.appSecret)
                        binding!!.rgTargetType.check(settingVo.getTargetTypeCheckId())
                        binding!!.etTargetId.setText(settingVo.targetId)
                        binding!!.etTitleTemplate.setText(settingVo.titleTemplate)
                    }
                }
            })
    }

    override fun initListeners() {
        binding!!.btnTest.setOnClickListener(this)
        binding!!.btnDel.setOnClickListener(this)
        binding!!.btnSave.setOnClickListener(this)
        binding!!.tvImportConfig.setOnClickListener(this)
        LiveEventBus.get(KEY_SENDER_TEST, String::class.java).observe(this) { mCountDownHelper?.finish() }
    }

    @SingleClick
    override fun onClick(v: View) {
        try {
            when (v.id) {

                R.id.tv_import_config -> {
                    showImportDialog()
                    return
                }

                R.id.btn_test -> {
                    val settingVo = checkSetting()
                    val name = binding!!.etName.text.toString().trim().takeIf { it.isNotEmpty() } ?: getString(R.string.test_sender_name)
                    val msgInfo = MsgInfo("sms", getString(R.string.test_phone_num), String.format(getString(R.string.test_sender_sms), name), Date(), getString(R.string.test_sim_info))
                    mCountDownHelper?.start()
                    QqBotUtils.sendMsg(settingVo, msgInfo)
                    LiveEventBus.get(KEY_SENDER_TEST, String::class.java).post("finish")
                    return
                }

                R.id.btn_del -> {
                    if (senderId <= 0 || isClone) {
                        popToBack()
                        return
                    }

                    MaterialDialog.Builder(requireContext())
                        .title(R.string.delete_sender_title)
                        .content(R.string.delete_sender_tips)
                        .positiveText(R.string.lab_yes)
                        .negativeText(R.string.lab_no)
                        .onPositive { _: MaterialDialog?, _: DialogAction? ->
                            viewModel.delete(senderId)
                            XToastUtils.success(R.string.delete_sender_toast)
                            popToBack()
                        }
                        .show()
                    return
                }

                R.id.btn_save -> {
                    val name = binding!!.etName.text.toString().trim()
                    if (TextUtils.isEmpty(name)) {
                        throw Exception(getString(R.string.invalid_name))
                    }

                    val status = if (binding!!.sbEnable.isChecked) 1 else 0
                    val settingVo = checkSetting()
                    if (isClone) senderId = 0
                    val senderNew = Sender(senderId, senderType, name, Gson().toJson(settingVo), status)
                    Log.d(TAG, "save sender: name=${senderNew.name}, type=${senderNew.type}")

                    viewModel.insertOrUpdate(senderNew)
                    XToastUtils.success(R.string.tipSaveSuccess)
                    popToBack()
                    return
                }
            }
        } catch (e: Exception) {
            XToastUtils.error(e.message.toString())
            e.printStackTrace()
            Log.e(TAG, "onClick error:$e")
        }
    }

    private fun showImportDialog() {
        val dialogView = View.inflate(requireContext(), R.layout.dialog_qq_bot_import, null)
        val etImport = dialogView.findViewById<android.widget.EditText>(R.id.et_import_config)

        // 若剪贴板内容形似 QQ 机器人配置，则自动填入
        try {
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(requireContext())?.toString().orEmpty()
            if (clip.contains("appId", ignoreCase = true) && clip.contains("targetId", ignoreCase = true)) {
                etImport.setText(clip.trim())
            }
        } catch (e: Exception) {
            Log.e(TAG, "read clipboard error: ${e.message}")
        }

        MaterialDialog.Builder(requireContext())
            .title(R.string.qq_bot_import_title)
            .customView(dialogView, false)
            .autoDismiss(false)
            .positiveText(R.string.imports)
            .negativeText(R.string.cancel)
            .onPositive { dialog: MaterialDialog?, _: DialogAction? ->
                try {
                    val cfg = QqBotSetting.parseImportConfig(etImport.text.toString())
                    val missing = mutableListOf<String>()
                    if (cfg.appId.isBlank()) missing.add("appId")
                    if (cfg.appSecret.isBlank()) missing.add("appSecret")
                    if (cfg.targetId.isBlank()) missing.add("targetId")
                    if (missing.isNotEmpty()) {
                        throw Exception(getString(R.string.qq_bot_import_invalid, missing.joinToString("/")))
                    }

                    binding!!.etAppId.setText(cfg.appId)
                    binding!!.etAppSecret.setText(cfg.appSecret)
                    binding!!.etTargetId.setText(cfg.targetId)
                    cfg.targetType?.let { targetType ->
                        binding!!.rgTargetType.check(
                            if (targetType == "group") R.id.rb_qq_target_group else R.id.rb_qq_target_user
                        )
                    }
                    cfg.titleTemplate?.let { binding!!.etTitleTemplate.setText(it) }
                    cfg.name?.takeIf { it.isNotBlank() }?.let { binding!!.etName.setText(it) }

                    XToastUtils.success(R.string.qq_bot_import_success)
                    dialog?.dismiss()
                } catch (e: Exception) {
                    XToastUtils.error(e.message.toString())
                }
            }
            .onNegative { dialog: MaterialDialog?, _: DialogAction? ->
                dialog?.dismiss()
            }
            .show()
    }

    private fun checkSetting(): QqBotSetting {
        val appId = binding!!.etAppId.text.toString().trim()
        val appSecret = binding!!.etAppSecret.text.toString().trim()
        val targetId = binding!!.etTargetId.text.toString().trim()
        if (TextUtils.isEmpty(appId) || TextUtils.isEmpty(appSecret) || TextUtils.isEmpty(targetId)) {
            throw Exception(getString(R.string.invalid_qq_bot_parameter))
        }
        val targetType = if (binding!!.rgTargetType.checkedRadioButtonId == R.id.rb_qq_target_group) "group" else "user"
        val titleTemplate = binding!!.etTitleTemplate.text.toString().trim()
        return QqBotSetting(appId, appSecret, targetType, targetId, titleTemplate)
    }

    override fun onDestroyView() {
        if (mCountDownHelper != null) mCountDownHelper!!.recycle()
        super.onDestroyView()
    }
}
