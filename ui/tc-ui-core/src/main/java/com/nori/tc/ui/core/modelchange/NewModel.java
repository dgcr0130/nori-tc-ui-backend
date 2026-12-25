package com.nori.tc.ui.core.modelchange;

/**
 * 새로 만들 루트와 브랜치입니다. 브랜치 이름은 {@link ModelProposal#modelName()}에 있습니다.
 *
 * @param createsRoot 루트도 새로 만들면 참이고, 있는 루트 아래에 브랜치만 만들면 거짓입니다.
 * @param maker 새 루트의 제조사이며, 정하지 않았으면 null입니다.
 * @param copyFrom 본뜨는 모델의 이름이며, 빈 모델에서 시작하면 null입니다.
 * @param copyVersion 본뜨는 버전의 이름이며, 빈 모델에서 시작하면 null입니다.
 */
public record NewModel(String root, boolean createsRoot, String suffix, String maker, String copyFrom, String copyVersion) {}
