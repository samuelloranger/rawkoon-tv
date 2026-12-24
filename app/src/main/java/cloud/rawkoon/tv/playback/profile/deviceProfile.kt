// Adapted from jellyfin-androidtv (util/profile/deviceProfile.kt), GPL-2.0: https://github.com/jellyfin/jellyfin-androidtv
package cloud.rawkoon.tv.playback.profile

import android.content.Context
import android.util.Size
import androidx.media3.common.MimeTypes
import cloud.rawkoon.tv.data.HdrOverride
import org.jellyfin.sdk.model.ServerVersion
import org.jellyfin.sdk.model.api.CodecType
import org.jellyfin.sdk.model.api.DlnaProfileType
import org.jellyfin.sdk.model.api.EncodingContext
import org.jellyfin.sdk.model.api.MediaStreamProtocol
import org.jellyfin.sdk.model.api.ProfileConditionValue
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod
import org.jellyfin.sdk.model.api.VideoRangeType
import org.jellyfin.sdk.model.deviceprofile.DeviceProfileBuilder
import org.jellyfin.sdk.model.deviceprofile.buildDeviceProfile

private val downmixSupportedAudioCodecs = arrayOf(
	Codec.Audio.AAC,
	Codec.Audio.MP2,
	Codec.Audio.MP3,
)

private val supportedAudioCodecs = arrayOf(
	Codec.Audio.AAC,
	Codec.Audio.AAC_LATM,
	Codec.Audio.AC3,
	Codec.Audio.ALAC,
	Codec.Audio.DCA,
	Codec.Audio.DTS,
	Codec.Audio.EAC3,
	Codec.Audio.FLAC,
	Codec.Audio.MLP,
	Codec.Audio.MP2,
	Codec.Audio.MP3,
	Codec.Audio.OPUS,
	Codec.Audio.PCM_ALAW,
	Codec.Audio.PCM_MULAW,
	Codec.Audio.PCM_S16LE,
	Codec.Audio.PCM_S20LE,
	Codec.Audio.PCM_S24LE,
	Codec.Audio.TRUEHD,
	Codec.Audio.VORBIS,
)

// The server drops any other audio codec from an HLS transcode of that container
private val hlsMpegTsAudioCodecs = arrayOf(
	Codec.Audio.AAC,
	Codec.Audio.AC3,
	Codec.Audio.EAC3,
	Codec.Audio.MP3,
)

// No TrueHD: media3 plays it from fMP4 with a broken audio clock (androidx/media#1519)
private val hlsFmp4AudioCodecs = arrayOf(
	Codec.Audio.AAC,
	Codec.Audio.AC3,
	Codec.Audio.EAC3,
	Codec.Audio.MP3,
	Codec.Audio.ALAC,
	Codec.Audio.FLAC,
	Codec.Audio.OPUS,
	Codec.Audio.DTS,
)

/**
 * Rawkoon: the official defaults (100 Mbps, AC3 passthrough, PGS direct play, HDR as the TV
 * reports it). ASS direct play, through libass, is off unless the user turns it on. [maxBitrate] and [maxResolution] (a picture height, 0 for no limit) are the user's
 * streaming-quality settings: anything above them is transcoded down. The audio, subtitle and HDR
 * parameters are the user's overrides.
 */
fun createDeviceProfile(
	context: Context,
	serverVersion: ServerVersion,
	maxBitrate: Int = 100_000_000,
	maxResolution: Int = 0,
	isAC3Enabled: Boolean = true,
	downMixAudio: Boolean = false,
	pgsDirectPlay: Boolean = true,
	assDirectPlay: Boolean = false,
	hdr10: HdrOverride = HdrOverride.AUTO,
	hdr10Plus: HdrOverride = HdrOverride.AUTO,
	dolbyVision: HdrOverride = HdrOverride.AUTO,
) = createDeviceProfile(
	mediaTest = MediaCodecCapabilitiesTest(context),
	maxBitrate = maxBitrate,
	maxResolution = maxResolution,
	isAC3Enabled = isAC3Enabled,
	downMixAudio = downMixAudio,
	assDirectPlay = assDirectPlay,
	pgsDirectPlay = pgsDirectPlay,
	hdr10 = hdr10,
	hdr10Plus = hdr10Plus,
	dolbyVision = dolbyVision,
	jellyfinTenEleven = serverVersion >= ServerVersion(10, 11, 0),
)

/** The picture height a codec can decode, lowered to the user's limit ([limit] 0 is none). */
private fun Size.cappedTo(limit: Int) = if (limit > 0 && height > limit) Size(width, limit) else this

fun createDeviceProfile(
	mediaTest: MediaCodecCapabilitiesTest,
	maxBitrate: Int,
	maxResolution: Int,
	isAC3Enabled: Boolean,
	downMixAudio: Boolean,
	assDirectPlay: Boolean,
	pgsDirectPlay: Boolean,
	jellyfinTenEleven: Boolean,
	hdr10: HdrOverride = HdrOverride.AUTO,
	hdr10Plus: HdrOverride = HdrOverride.AUTO,
	dolbyVision: HdrOverride = HdrOverride.AUTO,
) = buildDeviceProfile {
	val allowedAudioCodecs = when {
		downMixAudio -> downmixSupportedAudioCodecs
		!isAC3Enabled -> supportedAudioCodecs.filterNot { it == Codec.Audio.EAC3 || it == Codec.Audio.AC3 }.toTypedArray()
		else -> supportedAudioCodecs
	}

	val supportsHevc = mediaTest.supportsHevc()
	val supportsHevcMain10 = mediaTest.supportsHevcMain10()
	val hevcMainLevel = mediaTest.getHevcMainLevel()
	val hevcMain10Level = mediaTest.getHevcMain10Level()
	val supportsAVC = mediaTest.supportsAVC()
	val supportsAVCHigh10 = mediaTest.supportsAVCHigh10()
	val avcMainLevel = mediaTest.getAVCMainLevel()
	val avcHigh10Level = mediaTest.getAVCHigh10Level()
	val supportsAV1 = mediaTest.supportsAV1()
	val supportsAV1Main10 = mediaTest.supportsAV1Main10()
	val supportsVC1 = mediaTest.supportsVc1()
	val maxResolutionAVC = mediaTest.getMaxResolution(MimeTypes.VIDEO_H264).cappedTo(maxResolution)
	val maxResolutionHevc = mediaTest.getMaxResolution(MimeTypes.VIDEO_H265).cappedTo(maxResolution)
	val maxResolutionAV1 = mediaTest.getMaxResolution(MimeTypes.VIDEO_AV1).cappedTo(maxResolution)
	val maxResolutionVC1 = mediaTest.getMaxResolution(MimeTypes.VIDEO_VC1).cappedTo(maxResolution)

	/// HDR capabilities

	// Codecs, each format as the TV reports it unless the user's override says otherwise
	// AV1
	val supportsAV1DolbyVision = dolbyVision.resolve(mediaTest.supportsAV1DolbyVision())
	val supportsAV1HDR10 = hdr10.resolve(mediaTest.supportsAV1HDR10())
	val supportsAV1HDR10Plus = hdr10Plus.resolve(mediaTest.supportsAV1HDR10Plus())

	// HEVC
	val supportsHevcDolbyVision = dolbyVision.resolve(mediaTest.supportsHevcDolbyVision())
	// "Always" vouches for Dolby Vision itself, not its enhancement layer, which few TVs decode
	val supportsHevcHDR10 = hdr10.resolve(mediaTest.supportsHevcHDR10())
	val supportsHevcDolbyVisionEL = dolbyVision != HdrOverride.NEVER && supportsDoviProfile7(
		mediaTest.supportsHevcDolbyVisionEL(), KnownDefects.unreportedDoviProfile7Support,
		supportsHevcDolbyVision, supportsHevcMain10, supportsHevcHDR10,
	)
	val supportsHevcHDR10Plus = hdr10Plus.resolve(mediaTest.supportsHevcHDR10Plus())

	name = "AndroidTV-Default"

	/// Bitrate
	maxStaticBitrate = maxBitrate
	maxStreamingBitrate = maxBitrate

	/// Transcoding profiles
	// Video
	transcodingProfile {
		type = DlnaProfileType.VIDEO
		context = EncodingContext.STREAMING

		container = Codec.Container.TS
		protocol = MediaStreamProtocol.HLS

		if (supportsHevc) videoCodec(Codec.Video.HEVC)
		videoCodec(Codec.Video.H264)

		audioCodec(*hlsMpegTsAudioCodecs.filter(allowedAudioCodecs::contains).toTypedArray())

		copyTimestamps = false
		enableSubtitlesInManifest = true
	}

	// Second, so the server only picks it when TS can't carry the stream: Dolby Vision, DTS, FLAC
	transcodingProfile {
		type = DlnaProfileType.VIDEO
		context = EncodingContext.STREAMING

		container = Codec.Container.MP4
		protocol = MediaStreamProtocol.HLS

		if (supportsHevc) videoCodec(Codec.Video.HEVC)
		videoCodec(Codec.Video.H264)

		audioCodec(*hlsFmp4AudioCodecs.filter(allowedAudioCodecs::contains).toTypedArray())

		copyTimestamps = false
		enableSubtitlesInManifest = true
	}

	// Audio
	transcodingProfile {
		type = DlnaProfileType.AUDIO
		context = EncodingContext.STREAMING

		container = Codec.Container.TS
		protocol = MediaStreamProtocol.HLS

		audioCodec(Codec.Audio.AAC)
	}

	/// Direct play profiles
	// Video
	directPlayProfile {
		type = DlnaProfileType.VIDEO

		container(
			Codec.Container.ASF,
			Codec.Container.HLS,
			Codec.Container.M4V,
			Codec.Container.MKV,
			Codec.Container.MOV,
			Codec.Container.MP4,
			Codec.Container.OGM,
			Codec.Container.OGV,
			Codec.Container.TS,
			Codec.Container.VOB,
			Codec.Container.WEBM,
			Codec.Container.WMV,
			Codec.Container.XVID,
		)

		videoCodec(
			Codec.Video.AV1,
			Codec.Video.H264,
			Codec.Video.HEVC,
			Codec.Video.MPEG,
			Codec.Video.MPEG2VIDEO,
			Codec.Video.VC1,
			Codec.Video.VP8,
			Codec.Video.VP9,
		)

		audioCodec(*allowedAudioCodecs)
	}

	// Audio
	directPlayProfile {
		type = DlnaProfileType.AUDIO

		audioCodec(*allowedAudioCodecs)
	}

	/// Codec profiles
	// H264 profile
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.H264

		conditions {
			when {
				!supportsAVC -> ProfileConditionValue.VIDEO_PROFILE equals "none"
				else -> ProfileConditionValue.VIDEO_PROFILE inCollection listOfNotNull(
					"high",
					"main",
					"baseline",
					"constrained baseline",
					if (supportsAVCHigh10) "high 10" else null
				)
			}
		}
	}
	if (supportsAVC) {
		codecProfile {
			type = CodecType.VIDEO
			codec = Codec.Video.H264

			conditions {
				ProfileConditionValue.VIDEO_LEVEL lowerThanOrEquals avcMainLevel
			}

			applyConditions {
				ProfileConditionValue.VIDEO_PROFILE inCollection listOf(
					"high",
					"main",
					"baseline",
					"constrained baseline"
				)
			}
		}
	}
	if (supportsAVCHigh10) {
		codecProfile {
			type = CodecType.VIDEO
			codec = Codec.Video.H264

			conditions {
				ProfileConditionValue.VIDEO_LEVEL lowerThanOrEquals avcHigh10Level
			}

			applyConditions {
				ProfileConditionValue.VIDEO_PROFILE equals "high 10"
			}
		}
	}

	// H264 ref frames profile
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.H264

		conditions {
			ProfileConditionValue.REF_FRAMES lowerThanOrEquals 12
		}

		applyConditions {
			ProfileConditionValue.WIDTH greaterThanOrEquals 1200
		}
	}

	// H264 ref frames profile
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.H264

		conditions {
			ProfileConditionValue.REF_FRAMES lowerThanOrEquals 4
		}

		applyConditions {
			ProfileConditionValue.WIDTH greaterThanOrEquals 1900
		}
	}

	// HEVC profiles
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.HEVC

		conditions {
			when {
				!supportsHevc -> ProfileConditionValue.VIDEO_PROFILE equals "none"
				else -> ProfileConditionValue.VIDEO_PROFILE inCollection listOfNotNull(
					"main",
					if (supportsHevcMain10) "main 10" else null
				)
			}
		}
	}
	if (supportsHevc) {
		codecProfile {
			type = CodecType.VIDEO
			codec = Codec.Video.HEVC

			conditions {
				ProfileConditionValue.VIDEO_LEVEL lowerThanOrEquals hevcMainLevel
			}

			applyConditions {
				ProfileConditionValue.VIDEO_PROFILE equals "main"
			}
		}
	}
	if (supportsHevcMain10) {
		codecProfile {
			type = CodecType.VIDEO
			codec = Codec.Video.HEVC

			conditions {
				ProfileConditionValue.VIDEO_LEVEL lowerThanOrEquals hevcMain10Level
			}

			applyConditions {
				ProfileConditionValue.VIDEO_PROFILE equals "main 10"
			}
		}
	}

	// AV1 profile
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.AV1

		conditions {
			when {
				!supportsAV1 -> ProfileConditionValue.VIDEO_PROFILE equals "none"
				!supportsAV1Main10 -> ProfileConditionValue.VIDEO_PROFILE notEquals "main 10"
				else -> ProfileConditionValue.VIDEO_PROFILE notEquals "none"
			}
		}
	}

	// VC1 profile
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.VC1

		conditions {
			when {
				!supportsVC1 -> ProfileConditionValue.VIDEO_PROFILE equals "none"
				else -> ProfileConditionValue.VIDEO_PROFILE notEquals "none"
			}
		}
	}

	// Get max resolutions for common codecs
	// AVC
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.H264

		conditions {
			ProfileConditionValue.WIDTH lowerThanOrEquals maxResolutionAVC.width
			ProfileConditionValue.HEIGHT lowerThanOrEquals maxResolutionAVC.height
		}
	}

	// HEVC
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.HEVC

		conditions {
			ProfileConditionValue.WIDTH lowerThanOrEquals maxResolutionHevc.width
			ProfileConditionValue.HEIGHT lowerThanOrEquals maxResolutionHevc.height
		}
	}

	// AV1
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.AV1

		conditions {
			ProfileConditionValue.WIDTH lowerThanOrEquals maxResolutionAV1.width
			ProfileConditionValue.HEIGHT lowerThanOrEquals maxResolutionAV1.height
		}
	}

	// VC1
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.VC1

		conditions {
			ProfileConditionValue.WIDTH lowerThanOrEquals maxResolutionVC1.width
			ProfileConditionValue.HEIGHT lowerThanOrEquals maxResolutionVC1.height
		}
	}

	// The codecs without a limit of their own above still follow the user's
	if (maxResolution > 0) {
		listOf(Codec.Video.MPEG, Codec.Video.MPEG2VIDEO, Codec.Video.VP8, Codec.Video.VP9).forEach { name ->
			codecProfile {
				type = CodecType.VIDEO
				codec = name

				conditions {
					ProfileConditionValue.HEIGHT lowerThanOrEquals maxResolution
				}
			}
		}
	}

	/// HDR range types

	// The server offers a Dolby Vision stream copy only when the range types it may send are listed
	val rangeTypesAv1 = supportedRangeTypes(
		unsupportedAv1RangeTypes(jellyfinTenEleven, supportsAV1DolbyVision, supportsAV1HDR10, supportsAV1HDR10Plus),
	)
	val rangeTypesHevc = supportedRangeTypes(
		unsupportedHevcRangeTypes(
			jellyfinTenEleven, supportsHevcDolbyVision, supportsHevcDolbyVisionEL, supportsHevcHDR10, supportsHevcHDR10Plus,
			KnownDefects.hevcDoviHdr10PlusBug,
		),
	)

	// AV1
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.AV1

		conditions {
			ProfileConditionValue.VIDEO_RANGE_TYPE inCollection rangeTypesAv1
		}
	}

	// HEVC
	codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.HEVC

		conditions {
			ProfileConditionValue.VIDEO_RANGE_TYPE inCollection rangeTypesHevc
		}
	}

	// The player sees no Dolby Vision in MPEG-TS, so the server takes the fMP4 profile for it. This
	// also covers .ts files: they are remuxed to keep Dolby Vision rather than direct played without it
	if (VideoRangeType.DOVI.serialName in rangeTypesHevc) codecProfile {
		type = CodecType.VIDEO
		codec = Codec.Video.HEVC
		container = Codec.Container.TS

		conditions {
			ProfileConditionValue.VIDEO_RANGE_TYPE inCollection withoutDolbyVision(rangeTypesHevc)
		}
	}

	// Audio channel profile
	codecProfile {
		type = CodecType.VIDEO_AUDIO

		conditions {
			ProfileConditionValue.AUDIO_CHANNELS lowerThanOrEquals if (downMixAudio) 2 else 8
		}
	}

	/// Subtitle profiles
	// Jellyfin server only supports WebVTT subtitles in HLS, other text subtitles will be converted to WebVTT
	// which we do not want so only allow delivery over HLS for WebVTT subtitles
	subtitleProfile(Codec.Subtitle.VTT, embedded = true, hls = true, external = true)
	subtitleProfile(Codec.Subtitle.WEBVTT, embedded = true, hls = true, external = true)

	subtitleProfile(Codec.Subtitle.SRT, embedded = true, external = true)
	subtitleProfile(Codec.Subtitle.SUBRIP, embedded = true, external = true)
	subtitleProfile(Codec.Subtitle.TTML, embedded = true, external = true)

	// Not all subtitles can be loaded standalone by the player
	subtitleProfile(Codec.Subtitle.DVBSUB, embedded = true, encode = true)
	subtitleProfile(Codec.Subtitle.DVDSUB, embedded = true, encode = true)
	subtitleProfile(Codec.Subtitle.IDX, embedded = true, encode = true)
	subtitleProfile(Codec.Subtitle.PGS, embedded = pgsDirectPlay, encode = true)
	subtitleProfile(Codec.Subtitle.PGSSUB, embedded = pgsDirectPlay, encode = true)

	// ASS/SSA is supported via libass extension
	subtitleProfile(Codec.Subtitle.ASS, encode = true, embedded = assDirectPlay, external = assDirectPlay)
	subtitleProfile(Codec.Subtitle.SSA, encode = true, embedded = assDirectPlay, external = assDirectPlay)
}

// Little helper function to more easily define subtitle profiles
private fun DeviceProfileBuilder.subtitleProfile(
	format: String,
	embedded: Boolean = false,
	external: Boolean = false,
	hls: Boolean = false,
	encode: Boolean = false,
) {
	if (embedded) subtitleProfile(format, SubtitleDeliveryMethod.EMBED)
	if (external) subtitleProfile(format, SubtitleDeliveryMethod.EXTERNAL)
	if (hls) subtitleProfile(format, SubtitleDeliveryMethod.HLS)
	if (encode) subtitleProfile(format, SubtitleDeliveryMethod.ENCODE)
}
