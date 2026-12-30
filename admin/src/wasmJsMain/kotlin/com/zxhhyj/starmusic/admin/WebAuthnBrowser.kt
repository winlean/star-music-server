@file:OptIn(ExperimentalWasmJsInterop::class)

package com.zxhhyj.starmusic.admin

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise

@Serializable
data class AdminPasskeyDto(
    val credentialId: String,
    val label: String,
    val createdAt: Long,
    val lastUsedAt: Long? = null,
)

@Serializable
data class AdminPasskeysResponse(
    val passkeys: List<AdminPasskeyDto>,
)

@Serializable
data class AdminPasskeyRegisterOptionsResponse(
    val challenge: String,
    val rpId: String,
    val rpName: String,
    val userId: String,
    val userEmail: String,
    val excludeCredentialIds: List<String> = emptyList(),
)

@Serializable
data class AdminPasskeyRegisterVerifyRequest(
    val challenge: String,
    val label: String? = null,
    val credentialId: String,
    val clientDataJSON: String,
    val attestationObject: String,
    val transports: List<String> = emptyList(),
)

@Serializable
data class AdminPasskeyLoginOptionsRequest(
    val email: String? = null,
)

@Serializable
data class AdminPasskeyLoginOptionsResponse(
    val challenge: String,
    val rpId: String,
    val allowCredentialIds: List<String> = emptyList(),
)

@Serializable
data class AdminPasskeyLoginVerifyRequest(
    val challenge: String,
    val credentialId: String,
    val clientDataJSON: String,
    val authenticatorData: String,
    val signature: String,
)

@Serializable
internal data class BrowserAttestationPayload(
    val credentialId: String,
    val clientDataJSON: String,
    val attestationObject: String,
    val transports: List<String> = emptyList(),
)

@Serializable
internal data class BrowserAssertionPayload(
    val credentialId: String,
    val clientDataJSON: String,
    val authenticatorData: String,
    val signature: String,
)

@JsFun("""() => {
  try {
    return typeof window !== 'undefined'
      && typeof window.PublicKeyCredential !== 'undefined'
      && typeof navigator !== 'undefined'
      && typeof navigator.credentials !== 'undefined';
  } catch (e) {
    return false;
  }
}""")
internal external fun isPasskeySupported(): Boolean

@JsFun("""(optionsJson) => {
  const b64uToBytes = (str) => {
    const pad = '='.repeat((4 - (str.length % 4)) % 4);
    const b64 = (str + pad).replace(/-/g, '+').replace(/_/g, '/');
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  };
  const bytesToB64u = (buf) => {
    const bytes = new Uint8Array(buf);
    let bin = '';
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  };
  const opt = JSON.parse(optionsJson);
  const publicKey = {
    challenge: b64uToBytes(opt.challenge),
    rp: { id: opt.rpId, name: opt.rpName },
    user: {
      id: b64uToBytes(opt.userId),
      name: opt.userEmail,
      displayName: opt.userEmail,
    },
    pubKeyCredParams: [{ type: 'public-key', alg: -7 }],
    timeout: 60000,
    attestation: 'none',
    authenticatorSelection: {
      residentKey: 'required',
      requireResidentKey: true,
      userVerification: 'preferred',
    },
    excludeCredentials: (opt.excludeCredentialIds || []).map((id) => ({
      type: 'public-key',
      id: b64uToBytes(id),
    })),
  };
  return navigator.credentials.create({ publicKey }).then((cred) => {
    if (!cred) throw new Error('Passkey creation cancelled');
    const resp = cred.response;
    const transports = typeof resp.getTransports === 'function' ? resp.getTransports() : [];
    return JSON.stringify({
      credentialId: bytesToB64u(cred.rawId),
      clientDataJSON: bytesToB64u(resp.clientDataJSON),
      attestationObject: bytesToB64u(resp.attestationObject),
      transports,
    });
  });
}""")
private external fun jsCreatePasskey(optionsJson: String): Promise<JsString>

@JsFun("""(optionsJson) => {
  const b64uToBytes = (str) => {
    const pad = '='.repeat((4 - (str.length % 4)) % 4);
    const b64 = (str + pad).replace(/-/g, '+').replace(/_/g, '/');
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  };
  const bytesToB64u = (buf) => {
    const bytes = new Uint8Array(buf);
    let bin = '';
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  };
  const opt = JSON.parse(optionsJson);
  const publicKey = {
    challenge: b64uToBytes(opt.challenge),
    rpId: opt.rpId,
    timeout: 60000,
    userVerification: 'preferred',
  };
  if (opt.allowCredentialIds && opt.allowCredentialIds.length > 0) {
    publicKey.allowCredentials = opt.allowCredentialIds.map((id) => ({
      type: 'public-key',
      id: b64uToBytes(id),
    }));
  }
  return navigator.credentials.get({ publicKey }).then((cred) => {
    if (!cred) throw new Error('Passkey authentication cancelled');
    const resp = cred.response;
    return JSON.stringify({
      credentialId: bytesToB64u(cred.rawId),
      clientDataJSON: bytesToB64u(resp.clientDataJSON),
      authenticatorData: bytesToB64u(resp.authenticatorData),
      signature: bytesToB64u(resp.signature),
    });
  });
}""")
private external fun jsGetPasskey(optionsJson: String): Promise<JsString>

@JsFun("(err) => (err && err.message) ? String(err.message) : String(err)")
private external fun jsErrorMessage(err: JsAny): String

private suspend fun Promise<JsString>.awaitString(): String = suspendCancellableCoroutine { cont ->
    then(
        onFulfilled = { value ->
            if (cont.isActive) cont.resume(value.toString())
            null
        },
        onRejected = { error ->
            if (cont.isActive) cont.resumeWithException(IllegalStateException(jsErrorMessage(error)))
            null
        },
    )
}

internal object WebAuthnBrowser {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun create(options: AdminPasskeyRegisterOptionsResponse): BrowserAttestationPayload {
        val raw = jsCreatePasskey(json.encodeToString(AdminPasskeyRegisterOptionsResponse.serializer(), options)).awaitString()
        return json.decodeFromString(BrowserAttestationPayload.serializer(), raw)
    }

    suspend fun get(options: AdminPasskeyLoginOptionsResponse): BrowserAssertionPayload {
        val raw = jsGetPasskey(json.encodeToString(AdminPasskeyLoginOptionsResponse.serializer(), options)).awaitString()
        return json.decodeFromString(BrowserAssertionPayload.serializer(), raw)
    }
}
