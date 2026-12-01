package com.manh.marvelreader.model

data class ComicSeries(
    val title: String,
    val url: String
)

data class ComicChapter(
    val title: String,
    val url: String
)

data class OfflineChapter(
    val id: String,
    val title: String,
    val folderPath: String,
    val coverPath: String,
    val pageCount: Int,
    val lastReadPage: Int
)
