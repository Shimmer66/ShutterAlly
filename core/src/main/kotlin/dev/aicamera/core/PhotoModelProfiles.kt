package dev.aicamera.core

/** Runtime user configuration. Shared image credentials resolve from the current analysis connection. */
class PhotoModelProfiles(val analysis: UserPhotoApi?=null,val imageModel: String?=null,
    val separateImageApi: UserPhotoApi?=null) {
    init {
        require(imageModel==null || imageModel.isNotBlank() && imageModel.length<=128 && imageModel.none { it.isISOControl() })
        require(separateImageApi==null || imageModel==null)
        require(imageModel==null || analysis!=null) { "共享图片连接需要先配置摄影分析连接" }
    }
    val imageApi: UserPhotoApi? get()=separateImageApi ?: imageModel?.let { model ->
        analysis?.let { UserPhotoApi(it.baseUrl,it.key,model) }
    }
    val sharesConnection: Boolean get()=separateImageApi==null
    override fun toString()="PhotoModelProfiles([private])"
}
