#include <atomic>
#include <iostream>
#include <jni.h>
#include <new>
#include "SkData.h"
#include "SkImage.h"
#include "ganesh/GrBackendSurface.h"
#include "ganesh/gl/GrGLBackendSurface.h"
#include "include/gpu/ganesh/SkImageGanesh.h"
#include "ganesh/GrDirectContext.h"
#include "ganesh/gl/GrGLDirectContext.h"
#include "SkBitmap.h"
#include "SkShader.h"
#include "SkEncodedImageFormat.h"
#include "encode/SkPngEncoder.h"
#include "encode/SkJpegEncoder.h"
#include "encode/SkWebpEncoder.h"
#include "interop.hh"

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ImageKt__1nMakeRaster
  (JNIEnv* env, jclass jclass, jint width, jint height, jint colorType, jint alphaType, jlong colorSpacePtr, jbyteArray bytesArr, jint rowBytes) {
    SkColorSpace* colorSpace = reinterpret_cast<SkColorSpace*>(static_cast<uintptr_t>(colorSpacePtr));
    SkImageInfo imageInfo = SkImageInfo::Make(width,
                                              height,
                                              static_cast<SkColorType>(colorType),
                                              static_cast<SkAlphaType>(alphaType),
                                              sk_ref_sp<SkColorSpace>(colorSpace));
    void* bytes = env->GetPrimitiveArrayCritical(bytesArr, 0);
    sk_sp<SkImage> image = SkImages::RasterFromPixmapCopy(SkPixmap(imageInfo, bytes, rowBytes));
    env->ReleasePrimitiveArrayCritical(bytesArr, bytes, 0);
    return reinterpret_cast<jlong>(image.release());
}

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ImageKt__1nMakeRasterData
  (JNIEnv* env, jclass jclass, jint width, jint height, jint colorType, jint alphaType, jlong colorSpacePtr, jlong dataPtr, jint rowBytes) {
    SkColorSpace* colorSpace = reinterpret_cast<SkColorSpace*>(static_cast<uintptr_t>(colorSpacePtr));
    SkImageInfo imageInfo = SkImageInfo::Make(width,
                                              height,
                                              static_cast<SkColorType>(colorType),
                                              static_cast<SkAlphaType>(alphaType),
                                              sk_ref_sp<SkColorSpace>(colorSpace));
    SkData* data = reinterpret_cast<SkData*>(static_cast<uintptr_t>(dataPtr));
    sk_sp<SkImage> image = SkImages::RasterFromData(imageInfo, sk_ref_sp(data), rowBytes);
    return reinterpret_cast<jlong>(image.release());
}

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ImageKt__1nMakeFromBitmap
  (JNIEnv* env, jclass jclass, jlong bitmapPtr) {
    SkBitmap* bitmap = reinterpret_cast<SkBitmap*>(static_cast<uintptr_t>(bitmapPtr));
    sk_sp<SkImage> image = SkImages::RasterFromBitmap(*bitmap);
    return reinterpret_cast<jlong>(image.release());
}

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ImageKt__1nMakeFromPixmap
  (JNIEnv* env, jclass jclass, jlong pixmapPtr) {
    SkPixmap* pixmap = reinterpret_cast<SkPixmap*>(static_cast<uintptr_t>(pixmapPtr));
    sk_sp<SkImage> image = SkImages::RasterFromPixmap(*pixmap, nullptr, nullptr);
    return reinterpret_cast<jlong>(image.release());
}

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ImageKt__1nMakeFromEncoded
  (JNIEnv* env, jclass jclass, jbyteArray encodedArray, jint encodedLen) {
    jbyte* encoded = env->GetByteArrayElements(encodedArray, 0);
    sk_sp<SkData> encodedData = SkData::MakeWithCopy(encoded, encodedLen);
    env->ReleaseByteArrayElements(encodedArray, encoded, 0);

    sk_sp<SkImage> image = SkImages::DeferredFromEncodedData(encodedData);

    return reinterpret_cast<jlong>(image.release());
}

extern "C" JNIEXPORT void JNICALL Java_org_jetbrains_skia_ImageKt_Image_1nGetImageInfo
  (JNIEnv* env, jclass jclass, jlong ptr, jintArray imageInfoResult, jlongArray colorSpaceResultPtr) {
    SkImage* instance = reinterpret_cast<SkImage*>(static_cast<uintptr_t>(ptr));

    SkImageInfo imageInfo = instance->imageInfo();
    skija::ImageInfo::writeImageInfoForInterop(
        env, imageInfo, imageInfoResult, colorSpaceResultPtr
    );
}

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ImageKt__1nEncodeToData
  (JNIEnv* env, jclass jclass, jlong ptr, jint format, jint quality, jint pngCompressionLevel) {
    SkImage* instance = reinterpret_cast<SkImage*>(static_cast<uintptr_t>(ptr));
    SkEncodedImageFormat skFormat = static_cast<SkEncodedImageFormat>(format);
    if (!instance->isTextureBacked()) {
      switch (skFormat) {
        case SkEncodedImageFormat::kPNG: {
          SkPngEncoder::Options options = SkPngEncoder::Options();
          options.fZLibLevel = pngCompressionLevel;
          SkData* data = SkPngEncoder::Encode(nullptr, instance, options).release();
          return reinterpret_cast<jlong>(data);
        }
        case SkEncodedImageFormat::kJPEG: {
          SkJpegEncoder::Options options = SkJpegEncoder::Options();
          options.fQuality = quality;
          SkData* data = SkJpegEncoder::Encode(nullptr, instance, options).release();
          return reinterpret_cast<jlong>(data);
        }
        case SkEncodedImageFormat::kWEBP: {
          SkWebpEncoder::Options options = SkWebpEncoder::Options();
          options.fQuality = quality;
          SkData* data = SkWebpEncoder::Encode(nullptr, instance, options).release();
          return reinterpret_cast<jlong>(data);
        }
      default:
        env->ThrowNew(java::lang::RuntimeException::cls, "Only PNG, JPEG and WEBP formats are supported");
        break;
      }
    } else {
      env->ThrowNew(java::lang::RuntimeException::cls, "Textture backed images is not supported yet");
    }
    return 0;
}

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ImageKt_Image_1nMakeShader
  (JNIEnv* env, jclass jclass, jlong ptr, jint tmx, jint tmy, jint samplingVal1, jint samplingVal2, jfloatArray localMatrixArr) {
    SkImage* instance = reinterpret_cast<SkImage*>(static_cast<uintptr_t>(ptr));
    std::unique_ptr<SkMatrix> localMatrix = skMatrix(env, localMatrixArr);
    sk_sp<SkShader> shader = instance->makeShader(static_cast<SkTileMode>(tmx), static_cast<SkTileMode>(tmy), skija::SamplingMode::unpackFrom2Ints(env, samplingVal1, samplingVal2), localMatrix.get());
    return reinterpret_cast<jlong>(shader.release());
}


extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ImageKt_Image_1nPeekPixels
  (JNIEnv* env, jclass jclass, jlong ptr) {
    SkImage* instance = reinterpret_cast<SkImage*>(static_cast<uintptr_t>(ptr));
    SkPixmap* pixmap = new SkPixmap();
    if (instance->peekPixels(pixmap))
        return ptrToJlong(pixmap);
    else {
        delete pixmap;
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ImageKt__1nPeekPixelsToPixmap
  (JNIEnv* env, jclass jclass, jlong ptr, jlong pixmapPtr) {
    SkImage* instance = reinterpret_cast<SkImage*>(static_cast<uintptr_t>(ptr));
    SkPixmap* pixmap = reinterpret_cast<SkPixmap*>(static_cast<uintptr_t>(pixmapPtr));
    return instance->peekPixels(pixmap);
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ImageKt__1nReadPixelsBitmap
  (JNIEnv* env, jclass jclass, jlong ptr, jlong contextPtr, jlong bitmapPtr, jint srcX, jint srcY, jboolean cache) {
    SkImage* instance = reinterpret_cast<SkImage*>(static_cast<uintptr_t>(ptr));
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr));
    SkBitmap* bitmap = reinterpret_cast<SkBitmap*>(static_cast<uintptr_t>(bitmapPtr));
    auto cachingHint = cache ? SkImage::CachingHint::kAllow_CachingHint : SkImage::CachingHint::kDisallow_CachingHint;
    return instance->readPixels(context, bitmap->info(), bitmap->getPixels(), bitmap->pixmap().rowBytes(), srcX, srcY, cachingHint);
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ImageKt__1nReadPixelsPixmap
  (JNIEnv* env, jclass jclass, jlong ptr, jlong pixmapPtr, jint srcX, jint srcY, jboolean cache) {
    SkImage* instance = reinterpret_cast<SkImage*>(static_cast<uintptr_t>(ptr));
    SkPixmap* pixmap = reinterpret_cast<SkPixmap*>(static_cast<uintptr_t>(pixmapPtr));
    auto cachingHint = cache ? SkImage::CachingHint::kAllow_CachingHint : SkImage::CachingHint::kDisallow_CachingHint;
    return instance->readPixels(*pixmap, srcX, srcY, cachingHint);
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_jetbrains_skia_ImageKt__1nScalePixels
  (JNIEnv* env, jclass jclass, jlong ptr, jlong pixmapPtr, jint samplingOptionsVal1, jint samplingOptionsVal2, jboolean cache) {
    SkImage* instance = reinterpret_cast<SkImage*>(static_cast<uintptr_t>(ptr));
    SkPixmap* pixmap = reinterpret_cast<SkPixmap*>(static_cast<uintptr_t>(pixmapPtr));
    auto cachingHint = cache ? SkImage::CachingHint::kAllow_CachingHint : SkImage::CachingHint::kDisallow_CachingHint;
    return instance->scalePixels(*pixmap, skija::SamplingMode::unpackFrom2Ints(env, samplingOptionsVal1, samplingOptionsVal2), cachingHint);
}

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_ImageKt__1nAdoptTextureFrom
  (JNIEnv* env, jclass jclass, jlong contextPtr, jlong backendTexturePtr, jint surfaceOrigin, jint colorType) {
    GrBackendTexture* backendTexture = reinterpret_cast<GrBackendTexture*>(static_cast<uintptr_t>(backendTexturePtr));
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr));

    sk_sp<SkImage> image = SkImages::AdoptTextureFrom(
        static_cast<GrRecordingContext*>(context),
        *backendTexture,
        static_cast<GrSurfaceOrigin>(surfaceOrigin),
        static_cast<SkColorType>(colorType)
    );
    return reinterpret_cast<jlong>(image.release());
}

namespace {
struct BorrowedTextureReleaseContext {
    JavaVM* vm;
    jobject callback;
    std::atomic<bool> notified;
    std::atomic<int> references;

    BorrowedTextureReleaseContext(JavaVM* vm, jobject callback)
        : vm(vm), callback(callback), notified(false), references(2) {}
};

void reportCallbackException(JNIEnv* env) {
    if (!env->ExceptionCheck()) {
        return;
    }
    jthrowable throwable = env->ExceptionOccurred();
    env->ExceptionClear();
    if (throwable == nullptr) {
        return;
    }
    env->CallVoidMethod(throwable, java::lang::Throwable::printStackTrace);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(throwable);
}

void invokeCallback(JNIEnv* env, jobject callback) {
    // JNI setup (notably NewGlobalRef) may leave an OOME pending. Never enter
    // Java with a pending exception; report it and clear it first.
    reportCallbackException(env);
    if (callback == nullptr) {
        return;
    }
    jobject result = env->CallObjectMethod(callback, kotlin::jvm::functions::Function0::invoke);
    if (result != nullptr) {
        env->DeleteLocalRef(result);
    }
    // Java exceptions must never unwind through the C++/Skia stack.
    reportCallbackException(env);
}

// Called from whichever thread Skia uses to release the borrowed texture. This
// only invokes the Java lambda; it must not call back into wlroots.
void notifyRelease(BorrowedTextureReleaseContext* context) {
    if (context == nullptr) {
        return;
    }
    if (context->notified.exchange(true, std::memory_order_acq_rel)) {
        return;
    }
    if (context->callback == nullptr) {
        return;
    }

    JavaVM* vm = context->vm;
    if (vm == nullptr) {
        std::cerr << "kons: cannot invoke borrowed texture release callback: JavaVM is unavailable" << std::endl;
        return;
    }

    JNIEnv* env = nullptr;
    bool attached = false;
    jint getEnvResult = vm->GetEnv(reinterpret_cast<void**>(&env), SKIKO_JNI_VERSION);
    if (getEnvResult == JNI_EDETACHED) {
        vm->AttachCurrentThread(AS_JNI_ENV_PTR(&env), nullptr);
        if (env == nullptr || vm->GetEnv(reinterpret_cast<void**>(&env), SKIKO_JNI_VERSION) != JNI_OK) {
            env = nullptr;
        } else {
            attached = true;
        }
    } else if (getEnvResult != JNI_OK) {
        env = nullptr;
    }
    if (env == nullptr) {
        std::cerr << "kons: cannot invoke borrowed texture release callback: JNI environment is unavailable" << std::endl;
        return;
    }

    invokeCallback(env, context->callback);
    env->DeleteGlobalRef(context->callback);
    context->callback = nullptr;

    if (attached) {
        vm->DetachCurrentThread();
    }
}

void releaseReference(BorrowedTextureReleaseContext* context) {
    if (context->references.fetch_sub(1, std::memory_order_acq_rel) == 1) {
        delete context;
    }
}

void releaseBorrowedTexture(SkImages::ReleaseContext releaseContext) {
    auto* context = static_cast<BorrowedTextureReleaseContext*>(releaseContext);
    if (context == nullptr) {
        return;
    }
    notifyRelease(context);
    releaseReference(context);
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_org_jetbrains_skia_BorrowedImageInterop__1nBorrowTextureFrom
  (JNIEnv* env, jclass jclass, jlong contextPtr, jlong backendTexturePtr, jint surfaceOrigin, jint colorType, jint alphaType, jlong colorSpacePtr, jobject onRelease) {
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>(static_cast<uintptr_t>(contextPtr));
    GrBackendTexture* backendTexture = reinterpret_cast<GrBackendTexture*>(static_cast<uintptr_t>(backendTexturePtr));
    SkColorSpace* colorSpace = reinterpret_cast<SkColorSpace*>(static_cast<uintptr_t>(colorSpacePtr));

    if (context == nullptr || backendTexture == nullptr) {
        if (onRelease != nullptr) {
            invokeCallback(env, onRelease);
        }
        return 0;
    }

    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        vm = nullptr;
    }
    jobject callback = onRelease != nullptr ? env->NewGlobalRef(onRelease) : nullptr;
    jthrowable setupFailure = env->ExceptionOccurred();
    if (setupFailure != nullptr) {
        env->ExceptionClear();
    }

    if (setupFailure != nullptr || vm == nullptr || callback == nullptr) {
        if (callback != nullptr) {
            env->DeleteGlobalRef(callback);
        }
        invokeCallback(env, onRelease);
        if (setupFailure != nullptr) {
            env->Throw(setupFailure);
            env->DeleteLocalRef(setupFailure);
        } else {
            env->ThrowNew(java::lang::RuntimeException::cls,
                "Cannot retain the borrowed texture release callback");
        }
        return 0;
    }

    auto* releaseContext = new (std::nothrow) BorrowedTextureReleaseContext(vm, callback);
    if (releaseContext == nullptr) {
        invokeCallback(env, onRelease);
        env->DeleteGlobalRef(callback);
        auto errorClass = env->FindClass("java/lang/OutOfMemoryError");
        if (errorClass != nullptr) {
            env->ThrowNew(errorClass, "Cannot allocate borrowed texture release context");
            env->DeleteLocalRef(errorClass);
        }
        return 0;
    }
    sk_sp<SkImage> image = SkImages::BorrowTextureFrom(
        static_cast<GrRecordingContext*>(context),
        *backendTexture,
        static_cast<GrSurfaceOrigin>(surfaceOrigin),
        static_cast<SkColorType>(colorType),
        static_cast<SkAlphaType>(alphaType),
        sk_ref_sp<SkColorSpace>(colorSpace),
        releaseBorrowedTexture,
        releaseContext
    );
    if (image == nullptr) {
        // Skia creates its RefCntedCallback before validating and destroys it on
        // every failed wrap; that synchronously invokes releaseBorrowedTexture
        // and consumes Skia's reference. Notify defensively, then drop ours.
        notifyRelease(releaseContext);
        releaseReference(releaseContext);
        return 0;
    }
    // Skia now owns one reference until it releases the borrowed texture. Drop
    // the JNI-side reference; the texture itself is never deleted here.
    releaseReference(releaseContext);
    return reinterpret_cast<jlong>(image.release());
}
