package com.tom.rv2ide.language.services.kotlin.backend.analysis.services

import org.jetbrains.kotlin.com.intellij.mock.MockApplication
import org.jetbrains.kotlin.com.intellij.openapi.application.TransactionGuard
import org.jetbrains.kotlin.com.intellij.openapi.application.TransactionGuardImpl
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Key
import org.jetbrains.kotlin.com.intellij.psi.impl.DocumentCommitProcessor

internal object LiveJavaDocumentCommitServices {
  internal data class Installation(
      val documents: LiveJavaFileDocumentManager,
      val processor: LiveJavaDocumentCommitProcessor,
  )

  private val installationKey = Key.create<Installation>("acs.live.java.document.commit.services")

  fun install(application: MockApplication): Installation {
    check(!application.isDisposed)
    application.getUserData(installationKey)?.let { existing ->
      check(application.getComponentAdapter(FileDocumentManager::class.java.name).componentImplementation === LiveJavaFileDocumentManager::class.java)
      check(application.getComponentAdapter(DocumentCommitProcessor::class.java.name).componentImplementation === LiveJavaDocumentCommitProcessor::class.java)
      checkTransactionGuardRegistration(application)
      return existing
    }

    check(application.getComponentAdapter(DocumentCommitProcessor::class.java.name) == null) {
      "An application DocumentCommitProcessor is already registered"
    }
    val documentAdapter = requireNotNull(application.getComponentAdapter(FileDocumentManager::class.java.name))
    val delegate = application.getService(FileDocumentManager::class.java)
    check(delegate !is LiveJavaFileDocumentManager) {
      "Live Java FileDocumentManager exists without its installation record"
    }
    val transactionAdapter = application.getComponentAdapter(TransactionGuard::class.java.name)
    if (transactionAdapter == null) {
      application.registerService(TransactionGuard::class.java, TransactionGuardImpl::class.java)
    } else {
      check(TransactionGuardImpl::class.java.isAssignableFrom(transactionAdapter.componentImplementation)) {
        "Standalone Java commits require TransactionGuardImpl"
      }
    }

    val documents = LiveJavaFileDocumentManager(delegate)
    val processor = LiveJavaDocumentCommitProcessor(documents)
    val container = application.picoContainer
    container.unregisterComponent(FileDocumentManager::class.java.name)
    try {
      application.registerService(FileDocumentManager::class.java, documents)
      application.registerService(DocumentCommitProcessor::class.java, processor)
    } catch (failure: Throwable) {
      container.unregisterComponent(DocumentCommitProcessor::class.java.name)
      processor.dispose()
      container.unregisterComponent(FileDocumentManager::class.java.name)
      container.registerComponent(documentAdapter)
      throw failure
    }
    val installation = Installation(documents, processor)
    application.putUserData(installationKey, installation)
    check(application.getComponentAdapter(FileDocumentManager::class.java.name).componentImplementation === LiveJavaFileDocumentManager::class.java)
    check(application.getComponentAdapter(DocumentCommitProcessor::class.java.name).componentImplementation === LiveJavaDocumentCommitProcessor::class.java)
    checkTransactionGuardRegistration(application)
    return installation
  }

  private fun checkTransactionGuardRegistration(application: MockApplication) {
    val adapter = requireNotNull(application.getComponentAdapter(TransactionGuard::class.java.name))
    check(TransactionGuardImpl::class.java.isAssignableFrom(adapter.componentImplementation)) {
      "Standalone Java commits require TransactionGuardImpl"
    }
  }
}